package com.hsg.relay.routing;

import java.util.List;

import org.springframework.data.jpa.repository.JpaRepository;

public interface RoutingDocumentRepository extends JpaRepository<RoutingDocument, String> {
    /** 按标识前缀查询（如 DECISION- 决策记录、CONFIG 配置快照）。 */
    List<RoutingDocument> findByIdStartingWith(String prefix);
}
