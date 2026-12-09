package com.siwei.endpoint;

import java.util.Optional;
import javax.persistence.LockModeType;
import org.springframework.data.jpa.repository.*;
import org.springframework.data.repository.query.Param;

public interface EndpointProbeRepository extends JpaRepository<EndpointProbe, String> {
    Optional<EndpointProbe> findFirstByEndpointIdOrderByStartedAtDesc(String endpointId);
    @Modifying
    @Query(value = "UPDATE endpoint_probe p SET status='INTERRUPTED',finished_at=now(),details=p.details || :note "
            + "FROM endpoint_revision r WHERE r.id=p.revision_id AND p.status='RUNNING' "
            + "AND p.started_at < now() - (r.timeout_seconds * 6 + 30) * interval '1 second'", nativeQuery = true)
    void interruptExpired(@Param("note") String note);
    @Lock(LockModeType.PESSIMISTIC_WRITE)
    @Query("select p from EndpointProbe p where p.id = :id")
    Optional<EndpointProbe> lockById(@Param("id") String id);
}
