package com.cashi.customermanagement.domain.model.aggregates;

import jakarta.persistence.*;
import lombok.Getter;
import lombok.Setter;

import java.time.LocalDate;
import java.time.LocalDateTime;

/**
 * REQ-2026-0049: copia completa de una cartera subida (inicial o diaria), con todas las columnas
 * y filas tal como llegaron, para descargarla después como el mismo archivo.
 * Esta tabla es la cabecera de la carga. Las filas del archivo van, sin comprimir y en columnas
 * con el nombre real de cada columna del archivo, en una tabla propia de cashi_historico_db
 * (tabla_filas): cd_<inquilino>_<cartera>_<subcartera>_yyyy_MM_dd la diaria y cm_..._yyyy_MM_dd la
 * inicial de mes, una fila por registro.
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

    /** Nombres de las columnas tal como vinieron en el archivo, en su orden: JSON ["CJ", "NOMBRE", ...]. */
    @Lob
    @Column(name = "cabecera", columnDefinition = "LONGTEXT")
    private String cabecera;

    /** Tabla de cashi_historico_db con las filas de esta carga (cd_... o cm_...). */
    @Column(name = "tabla_filas", length = 64)
    private String tablaFilas;

    /** Columna de tabla_filas que corresponde a cada columna de la cabecera, en el mismo orden: JSON. */
    @Lob
    @Column(name = "columnas_tabla", columnDefinition = "LONGTEXT")
    private String columnasTabla;
}
