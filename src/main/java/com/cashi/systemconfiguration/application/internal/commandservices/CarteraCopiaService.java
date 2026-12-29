package com.cashi.systemconfiguration.application.internal.commandservices;

import com.cashi.customermanagement.domain.model.aggregates.CarteraCargaCopia;
import com.cashi.customermanagement.infrastructure.persistence.jpa.repositories.CarteraCargaCopiaRepository;
import com.cashi.shared.util.DailyFileDateUtil;
import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.dao.DataAccessException;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;

import java.text.Normalizer;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.time.ZoneId;
import java.util.*;
import java.util.regex.Pattern;

/**
 * REQ-2026-0049 (control de cambios 1): al subir una cartera inicial o diaria se guarda una copia
 * de todas sus columnas y filas, con el texto de cada celda tal como vino en el archivo, para
 * descargarla después desde Reportes > Cartera actualizada. Si el mismo día se vuelve a subir,
 * la copia se reemplaza.
 * <p>
 * La copia se ve en la BD como el archivo: cartera_carga_copia es la cabecera de cada carga y las
 * filas van en una tabla por subcartera, copia_&lt;inquilino&gt;_&lt;cartera&gt;_&lt;subcartera&gt;, con una
 * columna por cada columna del archivo (su mismo nombre) más id_copia y nro_fila. La tabla se crea
 * en la primera carga y, si un archivo trae una columna nueva, se le agrega.
 */
@Service
public class CarteraCopiaService {

    private static final Logger logger = LoggerFactory.getLogger(CarteraCopiaService.class);
    private static final ZoneId LIMA = ZoneId.of("America/Lima");
    private static final Pattern TABLA_VALIDA = Pattern.compile("copia_[a-z0-9_]{1,58}");
    /** Tope de valores por INSERT (MySQL admite 65.535 parámetros por sentencia). */
    static final int PARAMETROS_POR_INSERT = 60_000;
    static final int FILAS_POR_INSERT = 500;
    /** Largo máximo de un nombre de columna en MySQL. */
    static final int LARGO_COLUMNA = 64;
    private static final List<String> RESERVADAS = List.of("id_copia", "nro_fila");

    public static final String TIPO_INICIAL = "INICIAL";
    public static final String TIPO_DIARIA = "ACTUALIZACION";

    private final CarteraCargaCopiaRepository repository;
    private final ObjectMapper objectMapper;
    private final JdbcTemplate jdbc;
    private final TransactionTemplate tx;

    public CarteraCopiaService(CarteraCargaCopiaRepository repository, ObjectMapper objectMapper, JdbcTemplate jdbc,
                               PlatformTransactionManager transactionManager) {
        this.repository = repository;
        this.objectMapper = objectMapper;
        this.jdbc = jdbc;
        this.tx = new TransactionTemplate(transactionManager);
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
        LocalDate fecha = TIPO_DIARIA.equals(tipoCarga)
                ? DailyFileDateUtil.extractDate(fileName)
                    .orElseThrow(() -> new IllegalArgumentException(DailyFileDateUtil.MENSAJE_FECHA_INVALIDA))
                : LocalDate.now(LIMA);
        List<List<String>> datos = filas == null ? List.of() : filas;
        List<String> nombres = columnas.stream().map(c -> c == null ? "" : c).toList();
        String tabla = tabla(subPortfolioId);

        // El CREATE / ALTER va antes y fuera de la transacción: en MySQL un DDL la cerraría a la mitad
        List<String> enTabla = prepararTabla(tabla, nombres);

        CarteraCargaCopia copia = new CarteraCargaCopia();
        copia.setSubPortfolioId(subPortfolioId);
        copia.setTipoCarga(tipoCarga);
        copia.setFechaCartera(fecha);
        copia.setNombreArchivo(fileName == null || fileName.isBlank() ? null : fileName);
        copia.setFechaSubida(LocalDateTime.now(LIMA));
        copia.setRegistros(datos.size());
        copia.setColumnas(nombres.size());
        copia.setCabecera(json(nombres));
        copia.setTablaFilas(tabla);
        copia.setColumnasTabla(json(enTabla));

        int reemplazadas = tx.execute(estado -> {
            // Las filas de la copia reemplazada se borran solas (FK con ON DELETE CASCADE)
            int r = repository.borrarCarga(subPortfolioId, tipoCarga, fecha);
            repository.saveAndFlush(copia);
            insertarFilas(tabla, copia.getId(), enTabla, datos);
            return r;
        });
        logger.info("Copia de cartera guardada: id={}, tabla={}, subcartera={}, tipo={}, fecha={}, archivo={}, filas={}, columnas={}, reemplaza={}",
                copia.getId(), tabla, subPortfolioId, tipoCarga, fecha, fileName, datos.size(), nombres.size(), reemplazadas);
        return fecha;
    }

    /** copia_ + el mismo nombre base que las tablas ini_ de la subcartera (inquilino_cartera_subcartera). */
    String tabla(Integer subPortfolioId) {
        List<String> base = jdbc.query("SELECT i.codigo_inquilino, c.codigo_cartera, s.codigo_subcartera FROM subcarteras s "
                        + "JOIN carteras c ON c.id = s.id_cartera JOIN inquilinos i ON i.id = c.id_inquilino WHERE s.id = ?",
                (rs, n) -> (rs.getString(1) + "_" + rs.getString(2) + "_" + rs.getString(3)).toLowerCase(Locale.ROOT),
                subPortfolioId);
        if (base.isEmpty()) {
            throw new IllegalArgumentException("No existe la subcartera " + subPortfolioId);
        }
        String tabla = "copia_" + base.get(0);
        if (!TABLA_VALIDA.matcher(tabla).matches()) {
            throw new IllegalStateException("Nombre de tabla no válido para la copia: " + tabla);
        }
        return tabla;
    }

    /**
     * Crea la tabla de la subcartera si no existe y le agrega las columnas que falten. Devuelve, para
     * cada columna del archivo, el nombre de la columna de la tabla donde va.
     */
    List<String> prepararTabla(String tabla, List<String> nombres) {
        jdbc.execute("CREATE TABLE IF NOT EXISTS " + tabla + " ("
                + " id_copia BIGINT NOT NULL,"
                + " nro_fila INT NOT NULL,"
                + " PRIMARY KEY (id_copia, nro_fila),"
                + " CONSTRAINT fk_" + tabla + " FOREIGN KEY (id_copia) REFERENCES cartera_carga_copia (id) ON DELETE CASCADE"
                + ") ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_unicode_ci");
        List<String> deseadas = claves(nombres);
        for (int intento = 0; ; intento++) {
            Map<String, String> existentes = new HashMap<>();
            jdbc.query("SELECT column_name FROM information_schema.columns WHERE table_schema = DATABASE() AND table_name = ?",
                    rs -> { existentes.put(normal(rs.getString(1)), rs.getString(1)); }, tabla);
            List<String> enTabla = new ArrayList<>(deseadas.size());
            List<String> nuevas = new ArrayList<>();
            for (String d : deseadas) {
                String e = existentes.get(normal(d));
                enTabla.add(e != null ? e : d);
                if (e == null) {
                    nuevas.add(d);
                }
            }
            if (nuevas.isEmpty()) {
                return enTabla;
            }
            StringBuilder alter = new StringBuilder("ALTER TABLE ").append(tabla);
            for (int i = 0; i < nuevas.size(); i++) {
                alter.append(i == 0 ? " " : ", ").append("ADD COLUMN ").append(id(nuevas.get(i))).append(" TEXT NULL");
            }
            try {
                jdbc.execute(alter.toString());
                logger.info("Tabla {}: {} columna(s) nueva(s): {}", tabla, nuevas.size(), nuevas);
                return enTabla;
            } catch (DataAccessException e) {
                // Otra carga de la misma subcartera agregó la columna al mismo tiempo: se vuelve a leer
                if (intento >= 2) {
                    throw e;
                }
                logger.warn("Tabla {}: no se pudieron agregar columnas ({}), se reintenta", tabla, e.getMessage());
            }
        }
    }

    private void insertarFilas(String tabla, Long idCopia, List<String> columnas, List<List<String>> filas) {
        StringBuilder cabeza = new StringBuilder("INSERT INTO ").append(tabla).append(" (id_copia, nro_fila");
        for (String c : columnas) {
            cabeza.append(", ").append(id(c));
        }
        cabeza.append(") VALUES ");
        String marcas = "(" + String.join(", ", Collections.nCopies(columnas.size() + 2, "?")) + ")";
        int porInsert = Math.max(1, Math.min(FILAS_POR_INSERT, PARAMETROS_POR_INSERT / (columnas.size() + 2)));
        for (int desde = 0; desde < filas.size(); desde += porInsert) {
            int hasta = Math.min(desde + porInsert, filas.size());
            StringBuilder sql = new StringBuilder(cabeza);
            List<Object> params = new ArrayList<>((hasta - desde) * (columnas.size() + 2));
            for (int i = desde; i < hasta; i++) {
                sql.append(i == desde ? "" : ", ").append(marcas);
                params.add(idCopia);
                params.add(i + 1);
                List<String> fila = filas.get(i);
                for (int k = 0; k < columnas.size(); k++) {
                    String v = fila != null && k < fila.size() ? fila.get(k) : null;
                    params.add(v == null ? "" : v);
                }
            }
            jdbc.update(sql.toString(), params.toArray());
        }
    }

    /**
     * Nombre de columna para cada columna del archivo: el mismo nombre, recortado a lo que admite
     * MySQL. Si viene vacío, COLUMNA_n; si se repite (MySQL no distingue mayúsculas ni tildes en los
     * nombres de columna), con _2, _3... para no perder ningún valor.
     */
    static List<String> claves(List<String> nombres) {
        Set<String> usadas = new HashSet<>();
        RESERVADAS.forEach(r -> usadas.add(normal(r)));
        List<String> r = new ArrayList<>(nombres.size());
        for (int i = 0; i < nombres.size(); i++) {
            String base = limpiar(nombres.get(i));
            if (base.isEmpty()) {
                base = "COLUMNA_" + (i + 1);
            }
            String k = recortar(base, LARGO_COLUMNA);
            for (int n = 2; !usadas.add(normal(k)); n++) {
                String sufijo = "_" + n;
                k = recortar(base, LARGO_COLUMNA - sufijo.length()) + sufijo;
            }
            r.add(k);
        }
        return r;
    }

    /** Sin espacios al final (MySQL no los admite) ni caracteres fuera de utf8mb3 ni de control. */
    static String limpiar(String nombre) {
        StringBuilder b = new StringBuilder();
        nombre.strip().codePoints().forEach(cp -> b.append(cp > 0xFFFF || Character.isISOControl(cp) ? "_" : new String(Character.toChars(cp))));
        return b.toString().strip();
    }

    private static String recortar(String s, int largo) {
        return (s.length() <= largo ? s : s.substring(0, largo)).stripTrailing();
    }

    /** Como MySQL compara nombres de columna: sin mayúsculas ni tildes. */
    static String normal(String nombre) {
        return Normalizer.normalize(nombre, Normalizer.Form.NFD).replaceAll("\\p{M}", "").toLowerCase(Locale.ROOT).stripTrailing();
    }

    static String id(String columna) {
        return "`" + columna.replace("`", "``") + "`";
    }

    private String json(Object o) {
        try {
            return objectMapper.writeValueAsString(o);
        } catch (JsonProcessingException e) {
            throw new IllegalStateException("No se pudo guardar la cabecera: " + e.getMessage(), e);
        }
    }
}
