package com.cashi.systemconfiguration.interfaces.rest.resources;

import java.util.List;

/**
 * REQ-2026-0049: copia de la cartera subida, con el texto de cada celda tal como vino en el archivo.
 * loadType: INICIAL o ACTUALIZACION.
 */
public record CarteraCopiaResource(
        String loadType,
        String fileName,
        List<String> columnas,
        List<List<String>> filas
) {
}
