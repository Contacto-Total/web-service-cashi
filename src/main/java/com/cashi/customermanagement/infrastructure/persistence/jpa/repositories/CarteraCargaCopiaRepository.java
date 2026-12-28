package com.cashi.customermanagement.infrastructure.persistence.jpa.repositories;

import com.cashi.customermanagement.domain.model.aggregates.CarteraCargaCopia;
import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.Modifying;
import org.springframework.data.jpa.repository.Query;
import org.springframework.data.repository.query.Param;
import org.springframework.stereotype.Repository;
import org.springframework.transaction.annotation.Transactional;

import java.time.LocalDate;

@Repository
public interface CarteraCargaCopiaRepository extends JpaRepository<CarteraCargaCopia, Long> {

    @Transactional
    @Modifying
    @Query("DELETE FROM CarteraCargaCopia c WHERE c.subPortfolioId = :sub AND c.tipoCarga = :tipo AND c.fechaCartera = :fecha")
    int borrarCarga(@Param("sub") Integer sub, @Param("tipo") String tipo, @Param("fecha") LocalDate fecha);
}
