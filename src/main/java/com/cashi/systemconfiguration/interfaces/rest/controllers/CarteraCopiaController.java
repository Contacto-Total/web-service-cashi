package com.cashi.systemconfiguration.interfaces.rest.controllers;

import com.cashi.systemconfiguration.application.internal.commandservices.CarteraCopiaService;
import com.cashi.systemconfiguration.interfaces.rest.resources.CarteraCopiaResource;
import io.swagger.v3.oas.annotations.Operation;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.*;

import java.util.Map;

/**
 * REQ-2026-0049: la pantalla de carga manda aquí, después de cargar la cartera, la copia completa
 * del archivo para Reportes > Cartera actualizada.
 */
@RestController
@RequestMapping("/api/v1/system-config/header-configurations")
public class CarteraCopiaController {

    private static final Logger logger = LoggerFactory.getLogger(CarteraCopiaController.class);

    private final CarteraCopiaService carteraCopiaService;

    public CarteraCopiaController(CarteraCopiaService carteraCopiaService) {
        this.carteraCopiaService = carteraCopiaService;
    }

    @Operation(summary = "Guardar la copia completa de una cartera subida (REQ-2026-0049)")
    @PostMapping("/subportfolio/{subPortfolioId}/load-copy")
    public ResponseEntity<?> guardarCopia(@PathVariable Integer subPortfolioId,
                                          @RequestBody CarteraCopiaResource resource) {
        try {
            var fecha = carteraCopiaService.guardar(subPortfolioId, resource.loadType(), resource.fileName(),
                    resource.columnas(), resource.filas());
            return ResponseEntity.ok(Map.of("fechaCartera", fecha.toString(),
                    "registros", resource.filas() == null ? 0 : resource.filas().size()));
        } catch (IllegalArgumentException e) {
            return ResponseEntity.badRequest().body(Map.of("message", e.getMessage()));
        } catch (Exception e) {
            logger.error("No se pudo guardar la copia de la cartera (subcartera {}, {}): {}",
                    subPortfolioId, resource.fileName(), e.getMessage(), e);
            return ResponseEntity.status(HttpStatus.INTERNAL_SERVER_ERROR)
                    .body(Map.of("message", "No se pudo guardar la copia de la cartera: " + e.getMessage()));
        }
    }
}
