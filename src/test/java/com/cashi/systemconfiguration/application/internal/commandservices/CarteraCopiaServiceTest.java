package com.cashi.systemconfiguration.application.internal.commandservices;

import com.cashi.customermanagement.domain.model.aggregates.CarteraCargaCopia;
import com.cashi.customermanagement.infrastructure.persistence.jpa.repositories.CarteraCargaCopiaRepository;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;

import java.io.ByteArrayInputStream;
import java.io.File;
import java.nio.file.Files;
import java.time.LocalDate;
import java.time.ZoneId;
import java.util.List;
import java.util.zip.GZIPInputStream;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

/** REQ-2026-0049: copia completa de la cartera subida. */
class CarteraCopiaServiceTest {

    private final ObjectMapper json = new ObjectMapper();

    @Test
    void laDiariaTomaLaFechaDelNombreYReemplazaLaDelMismoDia() throws Exception {
        CarteraCargaCopiaRepository repo = mock(CarteraCargaCopiaRepository.class);
        when(repo.borrarCarga(any(), any(), any())).thenReturn(1);
        CarteraCopiaService s = new CarteraCopiaService(repo, json);

        LocalDate f = s.guardar(36, "ACTUALIZACION", "Cartera_INNOVAG_2026-12-27.xls",
                List.of("CJ", "NOMBRE", "MONTO"),
                List.of(List.of("00123", "MUÑOZ", "1,234.50"), List.of("4552000011112222", "Ana")));

        assertEquals(LocalDate.of(2026, 12, 27), f);
        verify(repo).borrarCarga(36, "ACTUALIZACION", LocalDate.of(2026, 12, 27));
        ArgumentCaptor<CarteraCargaCopia> c = ArgumentCaptor.forClass(CarteraCargaCopia.class);
        verify(repo).save(c.capture());
        CarteraCargaCopia g = c.getValue();
        assertEquals(2, g.getRegistros());
        assertEquals(3, g.getColumnas());
        assertEquals("Cartera_INNOVAG_2026-12-27.xls", g.getNombreArchivo());

        JsonNode raiz = json.readTree(new GZIPInputStream(new ByteArrayInputStream(g.getContenido())));
        assertEquals("[\"CJ\",\"NOMBRE\",\"MONTO\"]", raiz.get("columnas").toString());
        assertEquals("[\"00123\",\"MUÑOZ\",\"1,234.50\"]", raiz.get("filas").get(0).toString());
        assertEquals("[\"4552000011112222\",\"Ana\",\"\"]", raiz.get("filas").get(1).toString(),
                "la fila corta se completa con vacío");
    }

    @Test
    void laInicialTomaLaFechaDeHoy() {
        CarteraCargaCopiaRepository repo = mock(CarteraCargaCopiaRepository.class);
        LocalDate f = new CarteraCopiaService(repo, json).guardar(27, "INICIAL", "TRD_CASTIGO_202612.xlsx",
                List.of("A"), List.of(List.of("1")));
        assertEquals(LocalDate.now(ZoneId.of("America/Lima")), f);
    }

    @Test
    void rechazaTipoOFechaInvalidosSinGuardar() {
        CarteraCargaCopiaRepository repo = mock(CarteraCargaCopiaRepository.class);
        CarteraCopiaService s = new CarteraCopiaService(repo, json);
        assertThrows(IllegalArgumentException.class, () -> s.guardar(1, "OTRO", "x_2026-12-01.xls", List.of("A"), List.of()));
        assertThrows(IllegalArgumentException.class, () -> s.guardar(1, "ACTUALIZACION", "sin_fecha.xls", List.of("A"), List.of()));
        assertThrows(IllegalArgumentException.class, () -> s.guardar(1, "ACTUALIZACION", "x_2026-12-01.xls", List.of(), List.of()));
        verify(repo, never()).save(any());
    }

    /** Manual: comprime la copia que manda el front (JSON) y la deja en un archivo, para la prueba de punta a punta. */
    @Test
    void comprimeUnArchivoReal() throws Exception {
        String entrada = System.getenv("COPIA_JSON");
        if (entrada == null) return;
        JsonNode in = json.readTree(new File(entrada));
        List<String> columnas = json.convertValue(in.get("columnas"), json.getTypeFactory().constructCollectionType(List.class, String.class));
        List<List<String>> filas = json.convertValue(in.get("filas"), json.getTypeFactory().constructType(
                new com.fasterxml.jackson.core.type.TypeReference<List<List<String>>>() {}));
        CarteraCargaCopiaRepository repo = mock(CarteraCargaCopiaRepository.class);
        new CarteraCopiaService(repo, json).guardar(34, in.get("loadType").asText(), in.get("fileName").asText(), columnas, filas);
        ArgumentCaptor<CarteraCargaCopia> c = ArgumentCaptor.forClass(CarteraCargaCopia.class);
        verify(repo).save(c.capture());
        Files.write(new File(System.getenv("COPIA_SALIDA")).toPath(), c.getValue().getContenido());
        System.out.println("COPIA " + c.getValue().getRegistros() + " filas, " + c.getValue().getContenido().length + " bytes");
    }
}
