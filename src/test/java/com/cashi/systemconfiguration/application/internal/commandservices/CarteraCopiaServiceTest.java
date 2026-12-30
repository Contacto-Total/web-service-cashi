package com.cashi.systemconfiguration.application.internal.commandservices;

import com.cashi.customermanagement.domain.model.aggregates.CarteraCargaCopia;
import com.cashi.customermanagement.infrastructure.persistence.jpa.repositories.CarteraCargaCopiaRepository;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DataSourceTransactionManager;
import org.springframework.jdbc.datasource.DriverManagerDataSource;
import org.springframework.transaction.PlatformTransactionManager;

import java.sql.Timestamp;
import java.time.LocalDate;
import java.util.*;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

/** REQ-2026-0049: copia completa de la cartera subida, una tabla por carga en cashi_historico_db. */
class CarteraCopiaServiceTest {

    private final ObjectMapper json = new ObjectMapper();

    @Test
    void cadaColumnaDelArchivoTieneSuColumnaSinPerderNinguna() {
        assertEquals(List.of("CJ", "NOMBRE", "COLUMNA_3"), CarteraCopiaService.claves(List.of("CJ", " NOMBRE ", "  ")));
        assertEquals(List.of("CJ", "cj_2", "AÑO", "ano_2"), CarteraCopiaService.claves(List.of("CJ", "cj", "AÑO", "ano")),
                "MySQL no distingue mayúsculas ni tildes en los nombres de columna");
        assertEquals(List.of("NRO_FILA_2"), CarteraCopiaService.claves(List.of("NRO_FILA")),
                "la columna propia de la tabla queda reservada");
        String largo = "X".repeat(70);
        List<String> l = CarteraCopiaService.claves(List.of(largo, largo));
        assertEquals("X".repeat(64), l.get(0));
        assertEquals("X".repeat(62) + "_2", l.get(1));
        assertEquals("A_B", CarteraCopiaService.claves(List.of("A\u0007B")).get(0));
        assertEquals("`a``b`", CarteraCopiaService.id("a`b"));
    }

    @Test
    void elNombreEsComoElDeLaTablaHistoricaConPrefijoCdOCm() {
        JdbcTemplate jdbc = mock(JdbcTemplate.class);
        when(jdbc.query(anyString(), any(org.springframework.jdbc.core.RowMapper.class), eq(27))).thenReturn(List.of("foh_cas_cst"));
        CarteraCopiaService s = new CarteraCopiaService(mock(CarteraCargaCopiaRepository.class), json, jdbc,
                mock(PlatformTransactionManager.class));
        assertEquals("cd_foh_cas_cst_2026_12_28", s.tabla(27, "ACTUALIZACION", LocalDate.of(2026, 12, 28)));
        assertEquals("cm_foh_cas_cst_2026_12_01", s.tabla(27, "INICIAL", LocalDate.of(2026, 12, 1)));
        assertFalse(CarteraCopiaService.TABLA_VALIDA.matcher("cd_foh;drop_2026_12_28").matches());
    }

    @Test
    void rechazaTipoOFechaInvalidosSinGuardar() {
        CarteraCargaCopiaRepository repo = mock(CarteraCargaCopiaRepository.class);
        JdbcTemplate jdbc = mock(JdbcTemplate.class);
        CarteraCopiaService s = new CarteraCopiaService(repo, json, jdbc, mock(PlatformTransactionManager.class));
        assertThrows(IllegalArgumentException.class, () -> s.guardar(1, "OTRO", "x_2026-12-01.xls", List.of("A"), List.of()));
        assertThrows(IllegalArgumentException.class, () -> s.guardar(1, "ACTUALIZACION", "sin_fecha.xls", List.of("A"), List.of()));
        assertThrows(IllegalArgumentException.class, () -> s.guardar(1, "ACTUALIZACION", "x_2026-12-01.xls", List.of(), List.of()));
        verifyNoInteractions(repo, jdbc);
    }

    /**
     * Contra un MySQL real (COPIA_MYSQL_URL, con cashi_db y cashi_historico_db): crea la tabla de la
     * carga, la reemplaza si se vuelve a subir el mismo día y deja aparte la de otro día.
     * El repositorio JPA se simula con SQL directo.
     */
    @Test
    @EnabledIfEnvironmentVariable(named = "COPIA_MYSQL_URL", matches = ".+")
    void contraMysql() {
        DriverManagerDataSource ds = new DriverManagerDataSource(System.getenv("COPIA_MYSQL_URL"),
                System.getenv("COPIA_MYSQL_USER"), Objects.requireNonNullElse(System.getenv("COPIA_MYSQL_PASS"), ""));
        JdbcTemplate jdbc = new JdbcTemplate(ds);
        CarteraCargaCopiaRepository repo = mock(CarteraCargaCopiaRepository.class);
        when(repo.borrarCarga(any(), any(), any())).thenAnswer(i -> jdbc.update(
                "DELETE FROM cashi_db.cartera_carga_copia WHERE id_subcartera = ? AND tipo_carga = ? AND fecha_cartera = ?",
                i.getArgument(0), i.getArgument(1), i.getArgument(2)));
        when(repo.saveAndFlush(any())).thenAnswer(i -> {
            CarteraCargaCopia c = i.getArgument(0);
            jdbc.update("INSERT INTO cashi_db.cartera_carga_copia (id_subcartera, tipo_carga, fecha_cartera, nombre_archivo, fecha_subida, "
                            + "registros, columnas, cabecera, tabla_filas, columnas_tabla) VALUES (?,?,?,?,?,?,?,?,?,?)",
                    c.getSubPortfolioId(), c.getTipoCarga(), c.getFechaCartera(), c.getNombreArchivo(),
                    Timestamp.valueOf(c.getFechaSubida()), c.getRegistros(), c.getColumnas(), c.getCabecera(),
                    c.getTablaFilas(), c.getColumnasTabla());
            c.setId(jdbc.queryForObject("SELECT MAX(id) FROM cashi_db.cartera_carga_copia", Long.class));
            return c;
        });
        CarteraCopiaService s = new CarteraCopiaService(repo, json, jdbc, new DataSourceTransactionManager(ds));
        int sub = Integer.parseInt(System.getenv("COPIA_MYSQL_SUB"));
        String t27 = s.tabla(sub, "ACTUALIZACION", LocalDate.of(2026, 12, 27));
        String t28 = s.tabla(sub, "ACTUALIZACION", LocalDate.of(2026, 12, 28));

        List<List<String>> filas = new ArrayList<>();
        for (int i = 1; i <= 1201; i++) {
            filas.add(List.of(String.format("%05d", i), "Muñoz; \"x\"", "9202040009812622"));
        }
        s.guardar(sub, "ACTUALIZACION", "Cartera_2026-12-27.xlsx", List.of("CJ", "NOMBRE", "CUENTA"), filas);
        assertEquals(1201, jdbc.queryForObject("SELECT COUNT(*) FROM cashi_historico_db." + t27, Integer.class));
        assertEquals("00001|Muñoz; \"x\"|9202040009812622", jdbc.queryForObject(
                "SELECT CONCAT_WS('|', CJ, NOMBRE, CUENTA) FROM cashi_historico_db." + t27 + " WHERE nro_fila = 1", String.class));

        // Otro día, con otras columnas: otra tabla
        s.guardar(sub, "ACTUALIZACION", "Cartera_2026-12-28.xlsx", List.of("cj", "MORA"), List.of(List.of("1", "30")));
        assertEquals(List.of("nro_fila", "cj", "MORA"), columnas(jdbc, t28));

        // Se vuelve a subir el 27: la tabla se reemplaza entera y queda una sola cabecera de ese día
        s.guardar(sub, "ACTUALIZACION", "Cartera_2026-12-27.xlsx", List.of("CJ"), List.of(List.of("9")));
        assertEquals(List.of("nro_fila", "CJ"), columnas(jdbc, t27));
        assertEquals(1, jdbc.queryForObject("SELECT COUNT(*) FROM cashi_historico_db." + t27, Integer.class));
        assertEquals(1, jdbc.queryForObject("SELECT COUNT(*) FROM cashi_db.cartera_carga_copia WHERE fecha_cartera = '2026-12-27'", Integer.class));
        assertEquals(t27, jdbc.queryForObject("SELECT tabla_filas FROM cashi_db.cartera_carga_copia WHERE fecha_cartera = '2026-12-27'", String.class));
        assertEquals(0, jdbc.queryForObject("SELECT COUNT(*) FROM information_schema.tables WHERE table_schema = 'cashi_historico_db' "
                + "AND (table_name LIKE '%\\_nueva' OR table_name LIKE '%\\_vieja')", Integer.class), "no quedan tablas de paso");
    }

    private static List<String> columnas(JdbcTemplate jdbc, String tabla) {
        return jdbc.queryForList("SELECT column_name FROM information_schema.columns WHERE table_schema = 'cashi_historico_db' "
                + "AND table_name = ? ORDER BY ordinal_position", String.class, tabla);
    }
}
