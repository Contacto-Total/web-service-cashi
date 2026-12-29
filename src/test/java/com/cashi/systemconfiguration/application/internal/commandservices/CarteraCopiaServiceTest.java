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
import java.util.*;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

/** REQ-2026-0049: copia completa de la cartera subida, en columnas con el nombre real del archivo. */
class CarteraCopiaServiceTest {

    private final ObjectMapper json = new ObjectMapper();

    @Test
    void cadaColumnaDelArchivoTieneSuColumnaSinPerderNinguna() {
        assertEquals(List.of("CJ", "NOMBRE", "COLUMNA_3"), CarteraCopiaService.claves(List.of("CJ", " NOMBRE ", "  ")));
        assertEquals(List.of("CJ", "cj_2", "AÑO", "ano_2"), CarteraCopiaService.claves(List.of("CJ", "cj", "AÑO", "ano")),
                "MySQL no distingue mayúsculas ni tildes en los nombres de columna");
        assertEquals(List.of("id_copia_2", "NRO_FILA_2"), CarteraCopiaService.claves(List.of("id_copia", "NRO_FILA")),
                "las columnas propias de la tabla quedan reservadas");
        String largo = "X".repeat(70);
        List<String> l = CarteraCopiaService.claves(List.of(largo, largo));
        assertEquals("X".repeat(64), l.get(0));
        assertEquals("X".repeat(62) + "_2", l.get(1));
        assertEquals("A_B", CarteraCopiaService.claves(List.of("A\u0007B")).get(0));
        assertEquals("`a``b`", CarteraCopiaService.id("a`b"));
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
     * Contra un MySQL real (COPIA_MYSQL_URL, con las tablas de cashi_db que usa): crea la tabla de la
     * subcartera, agrega columnas nuevas, reemplaza la carga del mismo día y borra en cascada.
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
                "DELETE FROM cartera_carga_copia WHERE id_subcartera = ? AND tipo_carga = ? AND fecha_cartera = ?",
                i.getArgument(0), i.getArgument(1), i.getArgument(2)));
        when(repo.saveAndFlush(any())).thenAnswer(i -> {
            CarteraCargaCopia c = i.getArgument(0);
            jdbc.update("INSERT INTO cartera_carga_copia (id_subcartera, tipo_carga, fecha_cartera, nombre_archivo, fecha_subida, "
                            + "registros, columnas, cabecera, tabla_filas, columnas_tabla) VALUES (?,?,?,?,?,?,?,?,?,?)",
                    c.getSubPortfolioId(), c.getTipoCarga(), c.getFechaCartera(), c.getNombreArchivo(),
                    Timestamp.valueOf(c.getFechaSubida()), c.getRegistros(), c.getColumnas(), c.getCabecera(),
                    c.getTablaFilas(), c.getColumnasTabla());
            c.setId(jdbc.queryForObject("SELECT MAX(id) FROM cartera_carga_copia", Long.class));
            return c;
        });
        CarteraCopiaService s = new CarteraCopiaService(repo, json, jdbc, new DataSourceTransactionManager(ds));
        int sub = Integer.parseInt(System.getenv("COPIA_MYSQL_SUB"));
        String tabla = s.tabla(sub);

        List<List<String>> filas = new ArrayList<>();
        for (int i = 1; i <= 1201; i++) {
            filas.add(List.of(String.format("%05d", i), "Muñoz; \"x\"", "9202040009812622"));
        }
        s.guardar(sub, "ACTUALIZACION", "Cartera_2026-12-27.xlsx", List.of("CJ", "NOMBRE", "CUENTA"), filas);
        assertEquals(1201, jdbc.queryForObject("SELECT COUNT(*) FROM " + tabla, Integer.class));
        assertEquals("00001|Muñoz; \"x\"|9202040009812622", jdbc.queryForObject(
                "SELECT CONCAT_WS('|', CJ, NOMBRE, CUENTA) FROM " + tabla + " WHERE nro_fila = 1", String.class));

        // Otro día trae una columna nueva y otra escrita distinto: se agrega solo la nueva
        s.guardar(sub, "ACTUALIZACION", "Cartera_2026-12-28.xlsx", List.of("cj", "NOMBRE", "MORA"), List.of(List.of("1", "A", "30")));
        List<String> cols = jdbc.queryForList("SELECT column_name FROM information_schema.columns WHERE table_schema = DATABASE() "
                + "AND table_name = ? ORDER BY ordinal_position", String.class, tabla);
        assertEquals(List.of("id_copia", "nro_fila", "CJ", "NOMBRE", "CUENTA", "MORA"), cols);
        assertEquals("[\"CJ\",\"NOMBRE\",\"MORA\"]", jdbc.queryForObject(
                "SELECT columnas_tabla FROM cartera_carga_copia WHERE fecha_cartera = '2026-12-28'", String.class));
        assertEquals("[\"cj\",\"NOMBRE\",\"MORA\"]", jdbc.queryForObject(
                "SELECT cabecera FROM cartera_carga_copia WHERE fecha_cartera = '2026-12-28'", String.class));

        // Se vuelve a subir el 27: reemplaza la copia y sus filas
        s.guardar(sub, "ACTUALIZACION", "Cartera_2026-12-27.xlsx", List.of("CJ"), List.of(List.of("9")));
        assertEquals(1, jdbc.queryForObject("SELECT COUNT(*) FROM cartera_carga_copia WHERE fecha_cartera = '2026-12-27'", Integer.class));
        assertEquals(2, jdbc.queryForObject("SELECT COUNT(*) FROM " + tabla, Integer.class), "1 del 27 nuevo + 1 del 28");

        jdbc.update("DELETE FROM cartera_carga_copia WHERE id_subcartera = ?", sub);
        assertEquals(0, jdbc.queryForObject("SELECT COUNT(*) FROM " + tabla, Integer.class), "al borrar la cabecera se van sus filas");
    }
}
