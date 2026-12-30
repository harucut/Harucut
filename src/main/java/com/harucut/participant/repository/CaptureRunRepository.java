package com.harucut.participant.repository;

import com.harucut.participant.entity.CaptureRun;
import com.harucut.participant.enums.CaptureRunStatus;
import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.Query;
import org.springframework.data.repository.query.Param;

import java.util.Optional;

public interface CaptureRunRepository extends JpaRepository<CaptureRun, Long> {

    Optional<CaptureRun> findByPublicId(String publicId);

    // 합성 접수가 회차마다 줄을 서는 자리 — 같은 회차의 두 접수가 서로의 작업을 못 보고 둘 다 만들지 않게
    @Query(value = "select capture_run_id from capture_run where public_id = :publicId for update", nativeQuery = true)
    Optional<Long> lockByPublicId(@Param("publicId") String publicId);

    Optional<CaptureRun> findFirstByParticipantIdAndStatusOrderByIdDesc(Long participantId, CaptureRunStatus status);

    Optional<CaptureRun> findByActiveBoothDeviceId(Long boothDeviceId);
}
