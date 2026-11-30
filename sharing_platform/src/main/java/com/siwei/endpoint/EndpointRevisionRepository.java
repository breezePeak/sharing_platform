package com.siwei.endpoint;

import java.util.List;
import java.util.Optional;
import java.util.Set;
import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.Query;
import org.springframework.data.repository.query.Param;

public interface EndpointRevisionRepository extends JpaRepository<EndpointRevision, String> {
    Optional<EndpointRevision> findByEndpointIdAndRevision(String endpointId, long revision);

    @Query("select r from EndpointRevision r, Endpoint e where e.id in :ids and e.enabled = true "
            + "and r.endpointId = e.id and r.revision = e.revision "
            + "and (:routeScoped = true or (r.writeRoot is not null and r.probeDirectory is not null)) order by r.name, e.id")
    List<EndpointRevision> findCurrentPushCandidates(@Param("ids") Set<String> ids, @Param("routeScoped") boolean routeScoped);
}
