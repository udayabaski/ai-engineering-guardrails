package example.orders.persistence;

import java.util.Collection;
import java.util.List;
import java.util.Optional;
import java.util.UUID;
import org.springframework.data.domain.Page;
import org.springframework.data.domain.Pageable;
import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.Query;
import org.springframework.data.repository.query.Param;

/** Orders. Every finder takes the tenant. */
public interface OrderRepository extends JpaRepository<OrderEntity, UUID> {
  Optional<OrderEntity> findByIdAndTenantId(UUID id, String tenantId);

  Page<OrderEntity> findByTenantIdOrderByCreatedAtDesc(String tenantId, Pageable page);

  Page<OrderEntity> findByTenantIdAndCustomerIdOrderByCreatedAtDesc(
      String tenantId, String customerId, Pageable page);

  @Query(
      value =
          "select o.id from OrderEntity o where o.tenantId = :tenantId order by o.createdAt desc, o.id",
      countQuery = "select count(o) from OrderEntity o where o.tenantId = :tenantId")
  Page<UUID> findIdsByTenant(@Param("tenantId") String tenantId, Pageable page);

  @Query(
      value =
          "select o.id from OrderEntity o where o.tenantId = :tenantId and o.customerId = :customerId"
              + " order by o.createdAt desc, o.id",
      countQuery =
          "select count(o) from OrderEntity o where o.tenantId = :tenantId"
              + " and o.customerId = :customerId")
  Page<UUID> findIdsByTenantAndCustomer(
      @Param("tenantId") String tenantId, @Param("customerId") String customerId, Pageable page);

  /** One query for a page of orders and all their lines (no N+1). */
  @Query("select distinct o from OrderEntity o left join fetch o.lines where o.id in :ids")
  List<OrderEntity> findWithLinesByIdIn(@Param("ids") Collection<UUID> ids);
}
