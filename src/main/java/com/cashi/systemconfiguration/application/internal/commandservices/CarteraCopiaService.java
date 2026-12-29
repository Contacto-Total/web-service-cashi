package com.cashi.systemconfiguration.application.internal.commandservices;

import com.cashi.customermanagement.domain.model.aggregates.CarteraCargaCopia;
import com.cashi.customermanagement.infrastructure.persistence.jpa.repositories.CarteraCargaCopiaRepository;
import com.cashi.shared.util.DailyFileDateUtil;
import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.time.LocalDate;
import java.time.LocalDateTime;
import java.time.ZoneId;
import java.util.*;

/**
 * REQ-2026-0049 (control de cambios 1): al subir una cartera inicial o diaria se guarda una copia
 * de todas sus columnas y filas, con el texto de cada celda tal como vino en el archivo, para
 * descargarla después desde Reportes > Cartera actualizada. Si el mismo día se vuelve a subir,
 * la copia se reemplaza.
 * <p>
 * Sin comprimir, para poder verla en la BD: cartera_carga_copia es la cabecera de la carga y
 * cartera_carga_copia_fila tiene una fila por registro del archivo, con sus datos en un JSON
 * {"COLUMNA": "valor", ...} en el orden del archivo.
 */
@Service
public class CarteraCopiaService {

    private static final Logger logger = LoggerFactory.getLogger(CarteraCopiaService.class);
    private static final ZoneId LIMA = ZoneId.of("America/Lima");
    /** Filas por INSERT: ~1 KB cada una, muy por debajo del max_allowed_packet. */
    static final int FILAS_POR_INSERT = 500;

    public static final String TIPO_INICIAL = "INICIAL";
    public static final String TIPO_DIARIA = "ACTUALIZACION";

    private final CarteraCargaCopiaRepository repository;
    private final ObjectMapper objectMapper;
    private final JdbcTemplate jdbc;

    public CarteraCopiaService(CarteraCargaCopiaRepository repository, ObjectMapper objectMapper, JdbcTemplate jdbc) {
        this.repository = repository;
        this.objectMapper = objectMapper;
        this.jdbc = jdbc;
    }

    /**
     * Guarda la copia y devuelve la fecha de cartera con la que quedó.
     * Diaria: la fecha del nombre del archivo (la misma que exige la carga diaria). Inicial: hoy.
     */
    @Transactional
    public LocalDate guardar(Integer subPortfolioId, String tipoCarga, String fileName,
                             List<String> columnas, List<List<String>> filas) {
        if (!TIPO_INICIAL.equals(tipoCarga) && !TIPO_DIARIA.equals(tipoCarga)) {
            throw new IllegalArgumentException("Tipo de carga no válido: " + tipoCarga);
        }
        if (columnas == null || columnas.isEmpty()) {
            throw new IllegalArgumentException("El archivo no trae columnas");
        }
        LocalDate hoy = LocalDate.now(LIMA);
        LocalDate fecha = TIPO_DIARIA.equals(tipoCarga)
                ? DailyFileDateUtil.extractDate(fileName)
                    .orElseThrow(() -> new IllegalArgumentException(DailyFileDateUtil.MENSAJE_FECHA_INVALIDA))
                : hoy;
        List<List<String>> datos = filas == null ? List.of() : filas;
        List<String> nombres = columnas.stream().map(c -> c == null ? "" : c).toList();

        CarteraCargaCopia copia = new CarteraCargaCopia();
        copia.setSubPortfolioId(subPortfolioId);
        copia.setTipoCarga(tipoCarga);
        copia.setFechaCartera(fecha);
        copia.setNombreArchivo(fileName == null || fileName.isBlank() ? null : fileName);
        copia.setFechaSubida(LocalDateTime.now(LIMA));
        copia.setRegistros(datos.size());
        copia.setColumnas(nombres.size());
        try {
            copia.setCabecera(objectMapper.writeValueAsString(nombres));
        } catch (JsonProcessingException e) {
            throw new IllegalStateException("No se pudo guardar la cabecera: " + e.getMessage(), e);
        }

        // Las filas de la copia reemplazada se borran solas (FK con ON DELETE CASCADE)
        int reemplazadas = repository.borrarCarga(subPortfolioId, tipoCarga, fecha);
        repository.saveAndFlush(copia);
        insertarFilas(copia.getId(), nombres, datos);
        logger.info("Copia de cartera guardada: id={}, subcartera={}, tipo={}, fecha={}, archivo={}, filas={}, columnas={}, reemplaza={}",
                copia.getId(), subPortfolioId, tipoCarga, fecha, fileName, datos.size(), nombres.size(), reemplazadas);
        return fecha;
    }

    private void insertarFilas(Long idCopia, List<String> nombres, List<List<String>> filas) {
        List<String> claves = claves(nombres);
        for (int desde = 0; desde < filas.size(); desde += FILAS_POR_INSERT) {
            int hasta = Math.min(desde + FILAS_POR_INSERT, filas.size());
            StringBuilder sql = new StringBuilder("INSERT INTO cartera_carga_copia_fila (id_copia, nro_fila, datos) VALUES ");
            List<Object> params = new ArrayList<>((hasta - desde) * 3);
            for (int i = desde; i < hasta; i++) {
                sql.append(i == desde ? "(?, ?, ?)" : ", (?, ?, ?)");
                params.add(idCopia);
                params.add(i + 1);
                params.add(json(claves, filas.get(i)));
            }
            jdbc.update(sql.toString(), params.toArray());
        }
    }

    /** {"COLUMNA": "valor", ...} en el orden del archivo; cada fila con todas las columnas (vacío si no vino). */
    String json(List<String> claves, List<String> fila) {
        ObjectNode o = objectMapper.createObjectNode();
        for (int i = 0; i < claves.size(); i++) {
            String v = fila != null && i < fila.size() ? fila.get(i) : null;
            o.put(claves.get(i), v == null ? "" : v);
        }
        try {
            return objectMapper.writeValueAsString(o);
        } catch (JsonProcessingException e) {
            throw new IllegalStateException("No se pudo guardar la fila: " + e.getMessage(), e);
        }
    }

    /**
     * Nombre de cada columna dentro del JSON de la fila: el del archivo; si viene vacío, COLUMNA_n;
     * si se repite, con _2, _3... para no perder ningún valor. La cabecera guarda el nombre original.
     */
    static List<String> claves(List<String> nombres) {
        Set<String> usadas = new HashSet<>();
        List<String> r = new ArrayList<>(nombres.size());
        for (int i = 0; i < nombres.size(); i++) {
            String base = nombres.get(i).isBlank() ? "COLUMNA_" + (i + 1) : nombres.get(i);
            String k = base;
            for (int n = 2; !usadas.add(k); n++) {
                k = base + "_" + n;
            }
            r.add(k);
        }
        return r;
    }
}
