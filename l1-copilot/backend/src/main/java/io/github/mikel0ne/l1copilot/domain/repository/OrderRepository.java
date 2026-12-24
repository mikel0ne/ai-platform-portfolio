package io.github.mikel0ne.l1copilot.domain.repository;

import io.github.mikel0ne.l1copilot.domain.Order;
import jakarta.persistence.LockModeType;
import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.Lock;
import org.springframework.data.jpa.repository.Query;
import org.springframework.data.repository.query.Param;

import java.util.List;
import java.util.Optional;

public interface OrderRepository extends JpaRepository<Order, Long> {

    List<Order> findTop3ByUserIdOrderByOrderDateDesc(String userId);

    Optional<Order> findByIdAndUserId(Long id, String userId);

    // Concurrent writes of an order queue here, so each one checks the status the previous one left.
    @Lock(LockModeType.PESSIMISTIC_WRITE)
    @Query("select o from Order o where o.id = :id and o.userId = :userId")
    Optional<Order> lockByIdAndUserId(@Param("id") Long id, @Param("userId") String userId);
}
