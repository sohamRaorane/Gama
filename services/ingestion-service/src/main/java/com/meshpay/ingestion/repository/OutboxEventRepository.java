package com.meshpay.ingestion.repository;

import com.meshpay.ingestion.entity.OutboxEvent;
import java.util.UUID;
import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.stereotype.Repository;

/** Spring Data repository for durable ingestion events awaiting publication. */
@Repository
public interface OutboxEventRepository extends JpaRepository<OutboxEvent, UUID> {

    boolean existsByAggregateIdAndPublishedAtIsNotNull(UUID aggregateId);
}
