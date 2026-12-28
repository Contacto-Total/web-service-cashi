package com.cashi.systemconfiguration.application.internal.commandservices;

import com.cashi.customermanagement.domain.model.aggregates.CarteraCargaCopia;
import com.cashi.customermanagement.infrastructure.persistence.jpa.repositories.CarteraCargaCopiaRepository;
import com.cashi.shared.util.DailyFileDateUtil;
import com.fasterxml.jackson.core.JsonEncoding;
import com.fasterxml.jackson.core.JsonGenerator;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Service;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.time.ZoneId;
import java.util.List;
import java.util.zip.GZIPOutputStream;

/**
 * REQ-2026-0049 (control de cambios 1): al subir una cartera inicial o diaria se guarda una copia
 * de todas sus columnas y filas, con el texto de cada celda tal como vino en el archivo, para
 * descargarla después desde Reportes > Cartera actualizada. Si el mismo día se vuelve a subir,
 * la copia se reemplaza.
 */
@Service
public class CarteraCopiaService {

    private static final Logger logger = LoggerFactory.getLogger(CarteraCopiaService.class);
    private static final ZoneId LIMA = ZoneId.of("America/Lima");

    public static final String TIPO_INICIAL = "INICIAL";
    public static final String TIPO_DIARIA = "ACTUALIZACION";

    private final CarteraCargaCopiaRepository repository;
    private final ObjectMapper objectMapper;

    public CarteraCopiaService(CarteraCargaCopiaRepository repository, ObjectMapper objectMapper) {
        this.repository = repository;
        this.objectMapper = objectMapper;
    }

    /**
     * Guarda la copia y devuelve la fecha de cartera con la que quedó.
     * Diaria: la fecha del nombre del archivo (la misma que exige la carga diaria). Inicial: hoy.
     */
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

        CarteraCargaCopia copia = new CarteraCargaCopia();
        copia.setSubPortfolioId(subPortfolioId);
        copia.setTipoCarga(tipoCarga);
        copia.setFechaCartera(fecha);
        copia.setNombreArchivo(fileName == null || fileName.isBlank() ? null : fileName);
        copia.setFechaSubida(LocalDateTime.now(LIMA));
        copia.setRegistros(datos.size());
        copia.setColumnas(columnas.size());
        try {
            copia.setContenido(comprimir(columnas, datos));
        } catch (IOException e) {
            throw new IllegalStateException("No se pudo comprimir la copia: " + e.getMessage(), e);
        }

        int reemplazadas = repository.borrarCarga(subPortfolioId, tipoCarga, fecha);
        repository.save(copia);
        logger.info("Copia de cartera guardada: subcartera={}, tipo={}, fecha={}, archivo={}, filas={}, columnas={}, bytes={}, reemplaza={}",
                subPortfolioId, tipoCarga, fecha, fileName, datos.size(), columnas.size(),
                copia.getContenido().length, reemplazadas);
        return fecha;
    }

    /** gzip de {"columnas": [...], "filas": [[...], ...]}; cada fila con tantas celdas como columnas. */
    private byte[] comprimir(List<String> columnas, List<List<String>> filas) throws IOException {
        ByteArrayOutputStream salida = new ByteArrayOutputStream();
        try (GZIPOutputStream gzip = new GZIPOutputStream(salida);
             JsonGenerator json = objectMapper.getFactory().createGenerator(gzip, JsonEncoding.UTF8)) {
            json.writeStartObject();
            json.writeArrayFieldStart("columnas");
            for (String c : columnas) {
                json.writeString(c == null ? "" : c);
            }
            json.writeEndArray();
            json.writeArrayFieldStart("filas");
            for (List<String> fila : filas) {
                json.writeStartArray();
                for (int i = 0; i < columnas.size(); i++) {
                    String v = fila != null && i < fila.size() ? fila.get(i) : null;
                    json.writeString(v == null ? "" : v);
                }
                json.writeEndArray();
            }
            json.writeEndArray();
            json.writeEndObject();
        }
        return salida.toByteArray();
    }
}
