package com.cashi.systemconfiguration.application.internal.commandservices;

import com.cashi.customermanagement.domain.model.aggregates.CarteraCargaCopia;
import com.cashi.customermanagement.infrastructure.persistence.jpa.repositories.CarteraCargaCopiaRepository;
import com.cashi.shared.util.DailyFileDateUtil;
import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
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
 * Cada carga queda en su propia tabla de cashi_historico_db, con el mismo nombre que la tabla
 * histórica de la carga diaria (ini_&lt;inquilino&gt;_&lt;cartera&gt;_&lt;subcartera&gt;_yyyy_MM_dd) pero con
 * otro prefijo: cd_ para la carga diaria y cm_ para la carga inicial de mes. La fecha es la de la
 * cartera. La tabla tiene nro_fila y una columna por cada columna del archivo, con su mismo nombre.
 * cashi_db.cartera_carga_copia es la cabecera de cada carga (archivo, fecha, registros, tabla).
 */
@Service
public class CarteraCopiaService {

    private static final Logger logger = LoggerFactory.getLogger(CarteraCopiaService.class);
    private static final ZoneId LIMA = ZoneId.of("America/Lima");
    public static final String ESQUEMA = "cashi_historico_db";
    static final Pattern TABLA_VALIDA = Pattern.compile("c[dm]_[a-z0-9_]{1,40}_\\d{4}_\\d{2}_\\d{2}");
    /** Tope de valores por INSERT (MySQL admite 65.535 parámetros por sentencia). */
    static final int PARAMETROS_POR_INSERT = 60_000;
    static final int FILAS_POR_INSERT = 500;
    /** Largo máximo de un nombre de columna en MySQL. */
    static final int LARGO_COLUMNA = 64;
    private static final List<String> RESERVADAS = List.of("nro_fila");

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
        List<String> enTabla = claves(nombres);
        String tabla = tabla(subPortfolioId, tipoCarga, fecha);

        // Se llena una tabla aparte y recién al final toma el nombre definitivo: si algo falla a la
        // mitad, la copia anterior del mismo día sigue intacta. Los CREATE / RENAME van fuera de
        // la transacción porque en MySQL un DDL la cerraría.
        String nueva = tabla + "_nueva";
        jdbc.execute("DROP TABLE IF EXISTS " + q(nueva));
        jdbc.execute(crear(nueva, enTabla));
        insertarFilas(nueva, enTabla, datos);
        reemplazar(nueva, tabla);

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
            int r = repository.borrarCarga(subPortfolioId, tipoCarga, fecha);
            repository.saveAndFlush(copia);
            return r;
        });
        logger.info("Copia de cartera guardada: id={}, tabla={}.{}, subcartera={}, tipo={}, fecha={}, archivo={}, filas={}, columnas={}, reemplaza={}",
                copia.getId(), ESQUEMA, tabla, subPortfolioId, tipoCarga, fecha, fileName, datos.size(), nombres.size(), reemplazadas);
        return fecha;
    }

    /**
     * Filas de esos clientes en la copia de la última carga inicial de la subcartera, por código y con los nombres
     * de columna del archivo; las celdas vacías van en null. Vacío si no hay copia o si no tiene la columna del código.
     */
    public Map<String, Map<String, Object>> filasDeUltimaInicial(Integer subPortfolioId, String columnaCodigo,
                                                                 Collection<String> codigos) {
        Map<String, Map<String, Object>> filas = new HashMap<>();
        if (codigos.isEmpty()) {
            return filas;
        }
        List<String> tablas = jdbc.queryForList("SELECT tabla_filas FROM cashi_db.cartera_carga_copia "
                + "WHERE id_subcartera = ? AND tipo_carga = ? ORDER BY fecha_cartera DESC, id DESC LIMIT 1",
                String.class, subPortfolioId, TIPO_INICIAL);
        String tabla = tablas.isEmpty() ? null : tablas.get(0);
        if (tabla == null || !TABLA_VALIDA.matcher(tabla).matches()) {
            logger.warn("Subcartera {}: no hay copia de la carga inicial (tabla {})", subPortfolioId, tabla);
            return filas;
        }
        List<String> columna = jdbc.queryForList("SELECT column_name FROM information_schema.columns "
                + "WHERE table_schema = ? AND table_name = ?", String.class, ESQUEMA, tabla).stream()
                .filter(c -> normal(c).equals(normal(columnaCodigo))).toList();
        if (columna.isEmpty()) {
            logger.warn("Subcartera {}: la copia {} no existe o no tiene la columna {}", subPortfolioId, tabla, columnaCodigo);
            return filas;
        }
        String codigo = "TRIM(" + id(columna.get(0)) + ")";
        List<String> lista = new ArrayList<>(codigos);
        for (int i = 0; i < lista.size(); i += FILAS_POR_INSERT) {
            List<String> parte = lista.subList(i, Math.min(i + FILAS_POR_INSERT, lista.size()));
            for (Map<String, Object> leida : jdbc.queryForList("SELECT * FROM " + q(tabla) + " WHERE " + codigo + " IN ("
                    + String.join(", ", Collections.nCopies(parte.size(), "?")) + ") ORDER BY nro_fila", parte.toArray())) {
                Map<String, Object> fila = new LinkedHashMap<>();
                leida.forEach((c, v) -> fila.put(c, v == null || v.toString().isBlank() ? null : v));
                fila.remove("nro_fila");
                filas.put(leida.get(columna.get(0)).toString().trim(), fila);
            }
        }
        return filas;
    }

    /** cd_ (diaria) o cm_ (inicial de mes) + inquilino_cartera_subcartera + _yyyy_MM_dd. */
    String tabla(Integer subPortfolioId, String tipoCarga, LocalDate fecha) {
        List<String> base = jdbc.query("SELECT i.codigo_inquilino, c.codigo_cartera, s.codigo_subcartera FROM cashi_db.subcarteras s "
                        + "JOIN cashi_db.carteras c ON c.id = s.id_cartera JOIN cashi_db.inquilinos i ON i.id = c.id_inquilino WHERE s.id = ?",
                (rs, n) -> (rs.getString(1) + "_" + rs.getString(2) + "_" + rs.getString(3)).toLowerCase(Locale.ROOT),
                subPortfolioId);
        if (base.isEmpty()) {
            throw new IllegalArgumentException("No existe la subcartera " + subPortfolioId);
        }
        String prefijo = TIPO_DIARIA.equals(tipoCarga) ? "cd_" : "cm_";
        String tabla = prefijo + base.get(0) + "_" + DailyFileDateUtil.toArchiveDate(fecha);
        if (!TABLA_VALIDA.matcher(tabla).matches()) {
            throw new IllegalStateException("Nombre de tabla no válido para la copia: " + tabla);
        }
        return tabla;
    }

    private static String crear(String tabla, List<String> columnas) {
        StringBuilder sql = new StringBuilder("CREATE TABLE ").append(q(tabla)).append(" (nro_fila INT NOT NULL");
        for (String c : columnas) {
            sql.append(", ").append(id(c)).append(" TEXT NULL");
        }
        return sql.append(", PRIMARY KEY (nro_fila)) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_unicode_ci").toString();
    }

    /** La tabla llena toma el nombre definitivo; la que había del mismo día se borra. */
    private void reemplazar(String nueva, String tabla) {
        Integer existe = jdbc.queryForObject(
                "SELECT COUNT(*) FROM information_schema.tables WHERE table_schema = ? AND table_name = ?",
                Integer.class, ESQUEMA, tabla);
        if (existe != null && existe > 0) {
            String vieja = tabla + "_vieja";
            jdbc.execute("DROP TABLE IF EXISTS " + q(vieja));
            // Un solo RENAME: MySQL cambia los dos nombres a la vez
            jdbc.execute("RENAME TABLE " + q(tabla) + " TO " + q(vieja) + ", " + q(nueva) + " TO " + q(tabla));
            jdbc.execute("DROP TABLE IF EXISTS " + q(vieja));
        } else {
            jdbc.execute("RENAME TABLE " + q(nueva) + " TO " + q(tabla));
        }
    }

    private void insertarFilas(String tabla, List<String> columnas, List<List<String>> filas) {
        StringBuilder cabeza = new StringBuilder("INSERT INTO ").append(q(tabla)).append(" (nro_fila");
        for (String c : columnas) {
            cabeza.append(", ").append(id(c));
        }
        cabeza.append(") VALUES ");
        String marcas = "(" + String.join(", ", Collections.nCopies(columnas.size() + 1, "?")) + ")";
        int porInsert = Math.max(1, Math.min(FILAS_POR_INSERT, PARAMETROS_POR_INSERT / (columnas.size() + 1)));
        for (int desde = 0; desde < filas.size(); desde += porInsert) {
            int hasta = Math.min(desde + porInsert, filas.size());
            StringBuilder sql = new StringBuilder(cabeza);
            List<Object> params = new ArrayList<>((hasta - desde) * (columnas.size() + 1));
            for (int i = desde; i < hasta; i++) {
                sql.append(i == desde ? "" : ", ").append(marcas);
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

    /** Tabla de cashi_historico_db, con el nombre entre comillas. */
    private static String q(String tabla) {
        return ESQUEMA + "." + id(tabla);
    }

    private String json(Object o) {
        try {
            return objectMapper.writeValueAsString(o);
        } catch (JsonProcessingException e) {
            throw new IllegalStateException("No se pudo guardar la cabecera: " + e.getMessage(), e);
        }
    }
}
