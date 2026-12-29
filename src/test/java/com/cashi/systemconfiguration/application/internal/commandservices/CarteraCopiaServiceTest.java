package com.cashi.systemconfiguration.application.internal.commandservices;

import com.cashi.customermanagement.domain.model.aggregates.CarteraCargaCopia;
import com.cashi.customermanagement.infrastructure.persistence.jpa.repositories.CarteraCargaCopiaRepository;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import org.springframework.jdbc.core.JdbcTemplate;

import java.time.LocalDate;
import java.time.ZoneId;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.atomic.AtomicLong;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

/** REQ-2026-0049: copia completa de la cartera subida, sin comprimir (una fila por registro). */
class CarteraCopiaServiceTest {

    private final ObjectMapper json = new ObjectMapper();
    private JdbcTemplate jdbc;
    private CarteraCargaCopiaRepository repo;
    private final AtomicLong ids = new AtomicLong();

    /** Lo que llegó a cartera_carga_copia_fila, por id de copia, en el orden de nro_fila. */
    private final java.util.Map<Long, java.util.TreeMap<Integer, String>> tabla = new java.util.HashMap<>();
    private int inserts;

    @BeforeEach
    void base() {
        jdbc = mock(JdbcTemplate.class);
        when(jdbc.update(anyString(), any(Object[].class))).thenAnswer(i -> {
            String sql = i.getArgument(0);
            Object[] p = java.util.Arrays.copyOfRange(i.getArguments(), 1, i.getArguments().length);
            assertTrue(sql.startsWith("INSERT INTO cartera_carga_copia_fila (id_copia, nro_fila, datos) VALUES (?, ?, ?)"));
            assertEquals(p.length, sql.chars().filter(ch -> ch == '?').count());
            assertTrue(p.length / 3 <= CarteraCopiaService.FILAS_POR_INSERT);
            inserts++;
            for (int k = 0; k < p.length; k += 3) {
                assertNull(tabla.computeIfAbsent((Long) p[k], x -> new java.util.TreeMap<>()).put((Integer) p[k + 1], (String) p[k + 2]),
                        "nro_fila repetido");
            }
            return p.length / 3;
        });
        repo = mock(CarteraCargaCopiaRepository.class);
        when(repo.saveAndFlush(any())).thenAnswer(i -> {
            CarteraCargaCopia c = i.getArgument(0);
            c.setId(ids.incrementAndGet());
            return c;
        });
    }

    private List<String> filasGuardadas(long idCopia) {
        return new ArrayList<>(tabla.getOrDefault(idCopia, new java.util.TreeMap<>()).values());
    }

    @Test
    void laDiariaTomaLaFechaDelNombreYGuardaCadaFilaSinComprimir() {
        when(repo.borrarCarga(any(), any(), any())).thenReturn(1);
        CarteraCopiaService s = new CarteraCopiaService(repo, json, jdbc);

        LocalDate f = s.guardar(36, "ACTUALIZACION", "Cartera_INNOVAG_2026-12-27.xls",
                List.of("CJ", "NOMBRE", "MONTO"),
                List.of(List.of("00123", "MUÑOZ", "1,234.50"), List.of("4552000011112222", "Ana")));

        assertEquals(LocalDate.of(2026, 12, 27), f);
        verify(repo).borrarCarga(36, "ACTUALIZACION", LocalDate.of(2026, 12, 27));
        ArgumentCaptor<CarteraCargaCopia> c = ArgumentCaptor.forClass(CarteraCargaCopia.class);
        verify(repo).saveAndFlush(c.capture());
        CarteraCargaCopia g = c.getValue();
        assertEquals(2, g.getRegistros());
        assertEquals(3, g.getColumnas());
        assertEquals("Cartera_INNOVAG_2026-12-27.xls", g.getNombreArchivo());
        assertEquals("[\"CJ\",\"NOMBRE\",\"MONTO\"]", g.getCabecera());
        assertNull(g.getContenido(), "ya no se comprime");

        assertEquals(List.of(
                "{\"CJ\":\"00123\",\"NOMBRE\":\"MUÑOZ\",\"MONTO\":\"1,234.50\"}",
                "{\"CJ\":\"4552000011112222\",\"NOMBRE\":\"Ana\",\"MONTO\":\"\"}"), filasGuardadas(g.getId()),
                "en el orden del archivo, el texto tal cual y la fila corta completa con vacío");
    }

    @Test
    void unArchivoGrandeEntraEnVariosInsertsSinPerderFilas() {
        List<List<String>> filas = new ArrayList<>();
        for (int i = 1; i <= 1201; i++) {
            filas.add(List.of(String.valueOf(i), "x"));
        }
        new CarteraCopiaService(repo, json, jdbc).guardar(27, "INICIAL", "TRD.xlsx", List.of("N", "X"), filas);
        List<String> g = filasGuardadas(1);
        assertEquals(1201, g.size());
        assertEquals("{\"N\":\"1\",\"X\":\"x\"}", g.get(0));
        assertEquals("{\"N\":\"1201\",\"X\":\"x\"}", g.get(1200));
        assertEquals(1201, tabla.get(1L).lastKey());
        assertEquals(3, inserts, "500 + 500 + 201");
    }

    @Test
    void columnasRepetidasOSinNombreNoPierdenValores() {
        assertEquals(List.of("A", "COLUMNA_2", "A_2", "A_3"), CarteraCopiaService.claves(List.of("A", " ", "A", "A")));
        new CarteraCopiaService(repo, json, jdbc).guardar(27, "INICIAL", "x.xlsx",
                java.util.Arrays.asList("A", null, "A"), List.of(List.of("1", "2", "3")));
        assertEquals(List.of("{\"A\":\"1\",\"COLUMNA_2\":\"2\",\"A_2\":\"3\"}"), filasGuardadas(1));
    }

    @Test
    void laInicialTomaLaFechaDeHoy() {
        LocalDate f = new CarteraCopiaService(repo, json, jdbc).guardar(27, "INICIAL", "TRD_CASTIGO_202612.xlsx",
                List.of("A"), List.of(List.of("1")));
        assertEquals(LocalDate.now(ZoneId.of("America/Lima")), f);
    }

    @Test
    void rechazaTipoOFechaInvalidosSinGuardar() {
        CarteraCopiaService s = new CarteraCopiaService(repo, json, jdbc);
        assertThrows(IllegalArgumentException.class, () -> s.guardar(1, "OTRO", "x_2026-12-01.xls", List.of("A"), List.of()));
        assertThrows(IllegalArgumentException.class, () -> s.guardar(1, "ACTUALIZACION", "sin_fecha.xls", List.of("A"), List.of()));
        assertThrows(IllegalArgumentException.class, () -> s.guardar(1, "ACTUALIZACION", "x_2026-12-01.xls", List.of(), List.of()));
        verify(repo, never()).saveAndFlush(any());
        verify(repo, never()).borrarCarga(any(), any(), any());
    }
}
