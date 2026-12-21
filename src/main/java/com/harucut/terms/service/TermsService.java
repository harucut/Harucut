package com.harucut.terms.service;

import com.harucut.common.exception.BusinessException;
import com.harucut.common.exception.GlobalErrorCode;
import com.harucut.terms.dto.AgreementItem;
import com.harucut.terms.dto.TermsAgreementStatusResponse;
import com.harucut.terms.dto.TermsResponse;
import com.harucut.terms.entity.Terms;
import com.harucut.terms.entity.TermsAgreement;
import com.harucut.terms.entity.TermsAgreementHistory;
import com.harucut.terms.exception.TermsErrorCode;
import com.harucut.terms.repository.CurrentTermsVersionRepository;
import com.harucut.terms.repository.TermsAgreementHistoryRepository;
import com.harucut.terms.repository.TermsAgreementRepository;
import com.harucut.terms.repository.TermsRepository;
import com.harucut.user.repository.UserRepository;
import lombok.RequiredArgsConstructor;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.function.Function;
import java.util.stream.Collectors;

@Service
@RequiredArgsConstructor
@Transactional(readOnly = true)
public class TermsService {

    private final TermsRepository termsRepository;
    private final CurrentTermsVersionRepository currentTermsVersionRepository;
    private final TermsAgreementRepository termsAgreementRepository;
    private final TermsAgreementHistoryRepository termsAgreementHistoryRepository;
    private final UserRepository userRepository;

    // 공개 - 활성 약관의 현재 버전 목록
    public List<TermsResponse> getActiveTerms() {
        return currentTermsVersionRepository.findAllActive().stream()
                .map(TermsResponse::from)
                .toList();
    }

    // 내 동의 상태 조회. 응답의 기준은 agreement가 아니라 "활성 약관 목록"이다
    // 1) 내 agreement 전부를 terms_id -> 행 맵으로 뒤집는다 (약관당 1행 보장이라 이게 곧 최신 상태)
    // 2) 활성 약관마다 맵에서 내 행을 찾는다. 없으면 null -> NOT_AGREED
    // agreement 기준으로 돌면 안 건드린 약관이 응답에서 빠지고, 비활성 약관에 한 동의가 끼어든다
    public List<TermsAgreementStatusResponse> getMyAgreementStatus(String publicId) {
        Long userId = getUserId(publicId);

        Map<Long, TermsAgreement> byTermsId = termsAgreementRepository.findAllByUserId(userId).stream()
                .collect(Collectors.toMap(a -> a.getTerms().getId(), Function.identity()));

        return currentTermsVersionRepository.findAllActive().stream()
                .map(current -> TermsAgreementStatusResponse.of(
                        current, byTermsId.get(current.getTerms().getId())))
                .toList();
    }

    /** 한 번에 받는 항목 수 상한 — 약관은 몇 개뿐이다. */
    static final int MAX_AGREEMENT_ITEMS = 20;

    @Transactional
    public void agree(String publicId, List<AgreementItem> items) {
        /*
         * 같은 약관을 여러 번 넣거나 목록을 길게 보내면 한 요청이 항목마다 조회·이력 저장을 되풀이해 긴 트랜잭션과 이력 행을
         * 만들었다(2026-11-30 보안 점검). 항목 수를 묶고, 같은 약관은 한 번만 받는다.
         */
        if (items.size() > MAX_AGREEMENT_ITEMS) {
            throw new BusinessException(GlobalErrorCode.INVALID_INPUT_VALUE);
        }
        Long userId = getUserId(publicId);

        // 먼저 전부 찾고 검사한 뒤 쓴다. 같은 약관인지는 코드 글자가 아니라 찾아낸 약관 id 로 본다 — terms.code 콜레이션은
        // 대소문자·악센트를 가리지 않아 `tos`·`TOS`·`tós` 가 같은 약관이다(Codex 리뷰 #78).
        List<Terms> resolved = new ArrayList<>();
        Set<Long> seen = new HashSet<>();
        for (AgreementItem item : items) {
            Terms terms = termsRepository.findByCodeAndActiveTrue(item.code())
                    .orElseThrow(() -> new BusinessException(TermsErrorCode.TERMS_NOT_FOUND));
            if (!seen.add(terms.getId())) {
                throw new BusinessException(GlobalErrorCode.INVALID_INPUT_VALUE);
            }
            if (!item.agreed() && terms.isRequired()) {
                throw new BusinessException(TermsErrorCode.REQUIRED_TERMS_CANNOT_WITHDRAW);
            }
            resolved.add(terms);
        }

        for (int i = 0; i < items.size(); i++) {
            AgreementItem item = items.get(i);
            Terms terms = resolved.get(i);

            int currentVersion = currentTermsVersionRepository.findByTermsId(terms.getId())
                    .orElseThrow(() -> new BusinessException(TermsErrorCode.TERMS_NOT_FOUND))
                    .getTermsVersion().getVersion();

            termsAgreementRepository.findByUserIdAndTermsId(userId, terms.getId())
                    .ifPresentOrElse(
                            agreement -> agreement.update(currentVersion, item.agreed()),
                            () -> termsAgreementRepository.save(
                                    TermsAgreement.of(userId, terms, currentVersion, item.agreed())
                            )
                    );

            termsAgreementHistoryRepository.save(
                    TermsAgreementHistory.of(userId, terms.getCode(), currentVersion, item.agreed())
            );
        }
    }

    private Long getUserId(String publicId) {
        return userRepository.findByPublicId(publicId)
                .orElseThrow(() -> new BusinessException(GlobalErrorCode.NOT_FOUND, "User not found."))
                .getId();
    }
}
