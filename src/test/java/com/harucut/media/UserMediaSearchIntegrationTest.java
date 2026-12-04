package com.harucut.media;

import com.harucut.auth.service.JwtTokenService;
import com.harucut.media.entity.UserMedia;
import com.harucut.subscription.service.SubscriptionPolicyService;
import com.harucut.media.repository.UserMediaRepository;
import com.harucut.storage.service.FileStorageService;
import com.harucut.user.entity.User;
import com.harucut.user.repository.UserRepository;
import jakarta.persistence.EntityManager;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.webmvc.test.autoconfigure.AutoConfigureMockMvc;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.context.bean.override.mockito.MockitoBean;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.request.MockHttpServletRequestBuilder;
import org.springframework.transaction.annotation.Transactional;

import java.time.LocalDateTime;

import static org.mockito.BDDMockito.given;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.*;

@SpringBootTest
@AutoConfigureMockMvc
@ActiveProfiles("test")
@Transactional
class UserMediaSearchIntegrationTest {
    @Autowired MockMvc mvc;
    @Autowired UserRepository users;
    @Autowired UserMediaRepository media;
    @Autowired EntityManager em;
    @Autowired JwtTokenService jwt;
    @MockitoBean SubscriptionPolicyService retention;
    @MockitoBean FileStorageService storage;

    private User owner;
    private String bearer;

    @BeforeEach
    void setUp() {
        owner = users.save(User.localUser("history@example.org", "encoded", "history"));
        bearer = "Bearer " + jwt.createAccessToken(owner.getPublicId(), owner.getUserRole(), owner.getUserStatus()).value();
    }

    @Test
    void combinedFiltersPageOnlyOwnedVisibleMatchesInStableOrder() throws Exception {
        given(retention.resolveHistoryCutoff(owner.getId())).willReturn(LocalDateTime.parse("2026-12-01T12:00"));
        photo(owner, "가족.jpg", "2026-12-01T11:59:59");
        long first = photo(owner, "겨울 가족.jpg", "2026-12-01T12:00");
        long second = photo(owner, "가족과 여행.jpg", "2026-12-02T23:59:59.999999");
        long third = photo(owner, "가족 단체.jpg", "2026-12-02T23:59:59.999999");
        photo(owner, "친구.jpg", "2026-12-02T15:00");
        photo(owner, "가족 새벽.jpg", "2026-12-03T00:00");
        photo(users.save(User.localUser("other@example.org", "encoded", "other")), "남의 가족.jpg", "2026-12-02T20:00");

        for (int page = 0; page < 2; page++) {
            var response = mvc.perform(request().param("title", " 가족 ").param("startDate", "2026-12-01")
                            .param("endDate", "2026-12-02").param("page", String.valueOf(page)).param("size", "2"))
                    .andExpect(status().isOk()).andExpect(jsonPath("$.data.totalElements").value(3))
                    .andExpect(jsonPath("$.data.totalPages").value(2)).andExpect(jsonPath("$.data.number").value(page));
            if (page == 0) {
                response.andExpect(jsonPath("$.data.content[0].mediaId").value(third))
                        .andExpect(jsonPath("$.data.content[1].mediaId").value(second));
            } else {
                response.andExpect(jsonPath("$.data.content.length()").value(1))
                        .andExpect(jsonPath("$.data.content[0].mediaId").value(first));
            }
        }
    }

    @Test
    void titleMatchesLiteralSubstringIgnoringCase() throws Exception {
        long id = photo(owner, "2026 Trip_50%.jpg", "2026-12-01T10:00");
        photo(owner, "TRIPx500.jpg", "2026-12-02T10:00");
        mvc.perform(request().param("title", "trip_50%")).andExpect(status().isOk())
                .andExpect(jsonPath("$.data.totalElements").value(1))
                .andExpect(jsonPath("$.data.content[0].mediaId").value(id));
        mvc.perform(request().param("title", "바다")).andExpect(status().isOk())
                .andExpect(jsonPath("$.data.content").isEmpty()).andExpect(jsonPath("$.data.totalPages").value(0));
    }

    @Test
    void eachDateBoundIsOptionalAndIncludesItsWholeDay() throws Exception {
        long before = photo(owner, "전날.jpg", "2026-12-01T23:59:59");
        long midnight = photo(owner, "자정.jpg", "2026-12-02T00:00");
        photo(owner, "다음날.jpg", "2026-12-03T00:00");
        mvc.perform(request().param("startDate", "2026-12-02")).andExpect(status().isOk())
                .andExpect(jsonPath("$.data.totalElements").value(2));
        mvc.perform(request().param("endDate", "2026-12-01")).andExpect(status().isOk())
                .andExpect(jsonPath("$.data.totalElements").value(1))
                .andExpect(jsonPath("$.data.content[0].mediaId").value(before));
        mvc.perform(request().param("title", " ").param("startDate", "2026-12-02").param("endDate", "2026-12-02"))
                .andExpect(status().isOk()).andExpect(jsonPath("$.data.totalElements").value(1))
                .andExpect(jsonPath("$.data.content[0].mediaId").value(midnight));
    }

    @Test
    void invalidDateRangeAndFormatReturnBadRequest() throws Exception {
        mvc.perform(request().param("startDate", "2026-12-03").param("endDate", "2026-12-02"))
                .andExpect(status().isBadRequest()).andExpect(jsonPath("$.code").value("GEN-002"));
        mvc.perform(request().param("endDate", "2026-02-30"))
                .andExpect(status().isBadRequest()).andExpect(jsonPath("$.code").value("GEN-005"));
    }

    @Test
    void calendarMonthAndSearchRangeIntersectBeforePaging() throws Exception {
        photo(owner, "여행 1.jpg", "2026-12-30T12:00");
        long match = photo(owner, "여행 2.jpg", "2026-12-31T23:59:59");
        photo(owner, "여행 3.jpg", "2027-01-01T00:00");
        mvc.perform(request().param("month", "2026-12").param("title", "여행")
                        .param("startDate", "2026-12-31").param("endDate", "2027-01-01"))
                .andExpect(status().isOk()).andExpect(jsonPath("$.data.totalElements").value(1))
                .andExpect(jsonPath("$.data.content[0].mediaId").value(match));
        mvc.perform(request().param("month", "2026-12").param("startDate", "2027-01-01"))
                .andExpect(status().isOk()).andExpect(jsonPath("$.data.totalElements").value(0));
    }

    private MockHttpServletRequestBuilder request() {
        return get("/api/auth/user/media").header("Authorization", bearer);
    }

    private long photo(User user, String name, String createdAt) {
        var photo = media.saveAndFlush(UserMedia.of(user, user.getPublicId() + "/" + name, name));
        em.createNativeQuery("update user_media set created_at = :at where media_id = :id")
                .setParameter("at", LocalDateTime.parse(createdAt)).setParameter("id", photo.getId()).executeUpdate();
        em.clear();
        return photo.getId();
    }
}
