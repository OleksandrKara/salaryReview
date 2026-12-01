package com.salonreview.repo;

import com.salonreview.domain.SignNowConnection;
import jakarta.persistence.LockModeType;
import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.Lock;
import org.springframework.data.jpa.repository.Query;
import org.springframework.data.repository.query.Param;

import java.util.Optional;

public interface SignNowConnectionRepository extends JpaRepository<SignNowConnection, Long> {

    /** Row lock for the refresh-token exchange: two backend replicas must never spend the same
     * (rotating) refresh token at once. Call inside a transaction. */
    @Lock(LockModeType.PESSIMISTIC_WRITE)
    @Query("select c from SignNowConnection c where c.businessId = :businessId")
    Optional<SignNowConnection> findForUpdate(@Param("businessId") Long businessId);
}
