package com.cashi.customermanagement.domain.model.aggregates;

import jakarta.persistence.*;
import lombok.Getter;
import lombok.Setter;

import java.time.LocalDate;
import java.time.LocalDateTime;

/**
 * REQ-2026-0049: copia completa de una cartera subida (inicial o diaria), con todas las columnas
 * y filas tal como llegaron, para descargarla después como el mismo archivo.
 * El contenido va comprimido (gzip de un JSON {columnas, filas}) en una sola fila por carga.
 */
@Entity
@Table(name = "cartera_carga_copia", indexes = {
        @Index(name = "idx_ccc_sub_tipo_fecha", columnList = "id_subcartera, tipo_carga, fecha_cartera")
})
@Getter
@Setter
public class CarteraCargaCopia {

    @Id
    @GeneratedValue(strategy = GenerationType.IDENTITY)
    private Long id;

    @Column(name = "id_subcartera", nullable = false)
    private Integer subPortfolioId;

    /** INICIAL o ACTUALIZACION (diaria). */
    @Column(name = "tipo_carga", nullable = false, length = 20)
    private String tipoCarga;

    /** Diaria: la fecha del nombre del archivo. Inicial: el día en que se subió. */
    @Column(name = "fecha_cartera", nullable = false)
    private LocalDate fechaCartera;

    @Column(name = "nombre_archivo", length = 255)
    private String nombreArchivo;

    @Column(name = "fecha_subida", nullable = false)
    private LocalDateTime fechaSubida;

    @Column(name = "registros", nullable = false)
    private Integer registros;

    @Column(name = "columnas", nullable = false)
    private Integer columnas;

    @Lob
    @Column(name = "contenido", nullable = false, columnDefinition = "LONGBLOB")
    private byte[] contenido;
}
