package com.cashi.systemconfiguration.application.internal.commandservices;

import com.cashi.customermanagement.application.internal.commandservices.CustomerSyncService;
import com.cashi.customermanagement.domain.model.aggregates.Customer;
import com.cashi.customermanagement.domain.model.entities.ContactMethod;
import com.cashi.customermanagement.infrastructure.persistence.jpa.repositories.ContactMethodRepository;
import com.cashi.customermanagement.infrastructure.persistence.jpa.repositories.CustomerRepository;
import com.cashi.shared.domain.model.entities.FieldDefinition;
import com.cashi.shared.domain.model.entities.HeaderConfiguration;
import com.cashi.shared.domain.model.entities.SubPortfolio;
import com.cashi.shared.domain.model.valueobjects.LoadType;
import com.cashi.shared.infrastructure.persistence.jpa.repositories.FieldDefinitionRepository;
import com.cashi.shared.infrastructure.persistence.jpa.repositories.HeaderConfigurationRepository;
import com.cashi.shared.infrastructure.persistence.jpa.repositories.SubPortfolioRepository;
import com.cashi.shared.util.DailyFileDateUtil;
import com.cashi.shared.util.DataTypeValidator;
import com.cashi.shared.util.DateParserUtil;
import com.cashi.shared.util.SqlSanitizer;
import com.cashi.systemconfiguration.domain.services.HeaderConfigurationCommandService;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.transaction.support.TransactionTemplate;

import java.math.BigDecimal;
import java.sql.CallableStatement;
import java.sql.Types;
import java.util.Objects;
import java.util.Set;
import java.util.stream.Collectors;
import java.time.LocalDate;
import java.util.*;

@Service
public class HeaderConfigurationCommandServiceImpl implements HeaderConfigurationCommandService {

    private static final Logger logger = LoggerFactory.getLogger(HeaderConfigurationCommandServiceImpl.class);

    // Separa las columnas de origen de una cabecera derivada que concatena varias.
    private static final String SEPARADOR_ORIGEN = "+";

    // Regla de pago cumplido (carga diaria): la columna de deuda total se resuelve por definicion de
    // campo, no por nombre de cabecera, y la marca solo se escribe en las tablas que YA tienen la
    // columna pago_cumplido (aqui no se crea ninguna columna).
    private static final String CAMPO_DEUDA_TOTAL = "deuda_total_actual";
    private static final String COLUMNA_PAGO_CUMPLIDO = "pago_cumplido";
    private static final int PAGO_CUMPLIDO_CHUNK = 500;

    // Regla de fecha de contención (carga diaria): igual que pago_cumplido, solo se escribe en las tablas
    // que YA tienen la columna fecha_contencion (se crea al agregar la cabecera FECHA_CONTENCION).
    private static final String CAMPO_CONTENCION = "estado_contencion";
    // Definición de campo que marca una subcartera de una fila por deuda (en Interbank, el CJ).
    private static final String CAMPO_IDENTIFICADOR_DEUDA = "identificador_de_deuda";
    private static final String COLUMNA_CONTENCION = "contencion";
    private static final String COLUMNA_FECHA_CONTENCION = "fecha_contencion";
    private static final String COLUMNA_FECHA_PROCESO = "fecha_proceso";
    private static final String CONTENIDO = "CONTENIDO";
    private static final String NO_CONTENIDO = "NO CONTENIDO";

    private final HeaderConfigurationRepository headerConfigurationRepository;
    private final SubPortfolioRepository subPortfolioRepository;
    private final FieldDefinitionRepository fieldDefinitionRepository;
    private final JdbcTemplate jdbcTemplate;
    private final CustomerRepository customerRepository;
    private final ContactMethodRepository contactMethodRepository;
    private final CustomerSyncService customerSyncService;
    private final TransactionTemplate transactionTemplate;
    private final HistorialCarteraService historialCarteraService;
    private final CarteraCopiaService carteraCopiaService;

    // Tamaño del batch para operaciones de carga de identificadores (previene problemas de memoria)
    private static final int BATCH_SIZE_FOR_IDENTIFIER_LOAD = 10000;

    // Motor de importación: "sp" (staging + stored procedure set-based, DEFAULT) | "legacy" (fila por fila).
    // El modo "legacy" está DEPRECADO; se conserva solo para rollback de emergencia (app.import.engine=legacy).
    @Value("${app.import.engine:sp}")
    private String importEngine;

    public HeaderConfigurationCommandServiceImpl(
            HeaderConfigurationRepository headerConfigurationRepository,
            SubPortfolioRepository subPortfolioRepository,
            FieldDefinitionRepository fieldDefinitionRepository,
            JdbcTemplate jdbcTemplate,
            CustomerRepository customerRepository,
            ContactMethodRepository contactMethodRepository,
            CustomerSyncService customerSyncService,
            TransactionTemplate transactionTemplate,
            HistorialCarteraService historialCarteraService,
            CarteraCopiaService carteraCopiaService) {
        this.headerConfigurationRepository = headerConfigurationRepository;
        this.subPortfolioRepository = subPortfolioRepository;
        this.fieldDefinitionRepository = fieldDefinitionRepository;
        this.jdbcTemplate = jdbcTemplate;
        this.customerRepository = customerRepository;
        this.contactMethodRepository = contactMethodRepository;
        this.customerSyncService = customerSyncService;
        this.transactionTemplate = transactionTemplate;
        this.historialCarteraService = historialCarteraService;
        this.carteraCopiaService = carteraCopiaService;
    }

    @Override
    @Transactional
    public HeaderConfiguration createHeaderConfiguration(Integer subPortfolioId, Integer fieldDefinitionId,
                                                         String headerName, String dataType, String displayLabel,
                                                         String format, Boolean required, LoadType loadType,
                                                         String sourceField, String regexPattern) {
        // Validaciones de parámetros obligatorios
        if (subPortfolioId == null) {
            throw new IllegalArgumentException("El ID de subcartera es obligatorio");
        }
        if (headerName == null || headerName.trim().isEmpty()) {
            throw new IllegalArgumentException("El nombre de cabecera es obligatorio");
        }
        if (loadType == null) {
            throw new IllegalArgumentException("El tipo de carga es obligatorio");
        }

        // Validar que la subcartera existe
        SubPortfolio subPortfolio = subPortfolioRepository.findById(subPortfolioId)
                .orElseThrow(() -> new IllegalArgumentException("Subcartera no encontrada con ID: " + subPortfolioId));

        String tableName = buildTableName(subPortfolio, loadType);

        validateHeadersCanBeCreated(
                subPortfolio,
                loadType,
                List.of(new HeaderConfigurationData(fieldDefinitionId, headerName, dataType, displayLabel,
                        format, required, sourceField, regexPattern))
        );

        HeaderConfiguration headerConfig;

        // Si fieldDefinitionId es null o 0, es un campo personalizado
        if (fieldDefinitionId == null || fieldDefinitionId == 0) {
            // Campo personalizado - requiere dataType
            if (dataType == null || dataType.isBlank()) {
                throw new IllegalArgumentException("El tipo de dato (dataType) es obligatorio para campos personalizados");
            }

            // Validar que dataType sea válido
            if (!List.of("TEXTO", "NUMERICO", "FECHA", "BOOLEANO").contains(dataType.toUpperCase())) {
                throw new IllegalArgumentException("DataType inválido: " + dataType + ". Valores válidos: TEXTO, NUMERICO, FECHA, BOOLEANO");
            }

            // Crear configuración de campo personalizado
            headerConfig = new HeaderConfiguration(
                    subPortfolio, headerName, dataType.toUpperCase(),
                    displayLabel, format,
                    required != null ? (required ? 1 : 0) : 0, loadType
            );
        } else {
            // Campo vinculado al catálogo
            FieldDefinition fieldDefinition = fieldDefinitionRepository.findById(fieldDefinitionId)
                    .orElseThrow(() -> new IllegalArgumentException("Definición de campo no encontrada con ID: " + fieldDefinitionId));

            // Crear configuración vinculada al catálogo
            headerConfig = new HeaderConfiguration(
                    subPortfolio, fieldDefinition, headerName, displayLabel, format,
                    required != null ? (required ? 1 : 0) : 0, loadType
            );
        }

        // Setear campos de transformación si existen
        if (sourceField != null && !sourceField.isBlank()) {
            headerConfig.setSourceField(sourceField);
        }
        if (regexPattern != null && !regexPattern.isBlank()) {
            headerConfig.setRegexPattern(regexPattern);
        }

        HeaderConfiguration saved = headerConfigurationRepository.save(headerConfig);

        // Si la tabla existe, agregar la columna (incluso si tiene datos, la columna se agrega con valores NULL)
        if (dynamicTableExists(tableName)) {
            addColumnToTable(tableName, saved);
            logger.info("Columna '{}' agregada a tabla '{}' (registros existentes tendrán valor NULL)",
                       sanitizeColumnName(headerName), tableName);
        } else {
            logger.warn("La tabla '{}' no existe. La columna se creará cuando se cree la tabla.", tableName);
        }

        return saved;
    }

    @Override
    @Transactional
    public HeaderConfiguration updateHeaderConfiguration(Integer id, String displayLabel,
                                                         String format, Boolean required, LoadType loadType,
                                                         String regexPattern, Integer fieldDefinitionId) {
        HeaderConfiguration headerConfig = headerConfigurationRepository.findById(id)
                .orElseThrow(() -> new IllegalArgumentException("Configuración de cabecera no encontrada con ID: " + id));

        // Actualizar campos opcionales
        if (displayLabel != null && !displayLabel.isBlank()) {
            headerConfig.setDisplayLabel(displayLabel);
        }

        if (format != null) {
            headerConfig.setFormat(format);
        }

        if (required != null) {
            headerConfig.setRequired(required ? 1 : 0);
        }

        if (loadType != null) {
            headerConfig.setLoadType(loadType);
        }

        if (regexPattern != null) {
            headerConfig.setRegexPattern(regexPattern.isBlank() ? null : regexPattern);
        }

        if (fieldDefinitionId != null) {
            headerConfig.setFieldDefinition(fieldDefinitionId == 0 ? null : definicionLibre(headerConfig, fieldDefinitionId));
        }

        return headerConfigurationRepository.save(headerConfig);
    }

    /**
     * Dato del catálogo para enlazar a una cabecera existente. Un dato se enlaza a una sola cabecera por
     * subcartera y tipo de carga: lo resuelven por el enlace las reglas y los filtros de campaña. El tipo de
     * dato de la cabecera no cambia, porque la columna ya existe en la tabla.
     */
    private FieldDefinition definicionLibre(HeaderConfiguration cabecera, Integer fieldDefinitionId) {
        FieldDefinition definicion = fieldDefinitionRepository.findById(fieldDefinitionId)
                .orElseThrow(() -> new IllegalArgumentException("Definición de campo no encontrada con ID: " + fieldDefinitionId));
        headerConfigurationRepository.findBySubPortfolioAndLoadType(cabecera.getSubPortfolio(), cabecera.getLoadType()).stream()
                .filter(otra -> !otra.getId().equals(cabecera.getId()))
                .filter(otra -> otra.getFieldDefinition() != null && otra.getFieldDefinition().getId().equals(definicion.getId()))
                .findFirst()
                .ifPresent(otra -> {
                    throw new IllegalArgumentException("El dato «" + definicion.getFieldName()
                            + "» ya está enlazado a la cabecera " + otra.getHeaderName());
                });
        return definicion;
    }

    @Override
    @Transactional
    public void deleteHeaderConfiguration(Integer id) {
        HeaderConfiguration headerConfig = headerConfigurationRepository.findById(id)
                .orElseThrow(() -> new IllegalArgumentException("Configuración de cabecera no encontrada con ID: " + id));

        SubPortfolio subPortfolio = headerConfig.getSubPortfolio();
        LoadType loadType = headerConfig.getLoadType();
        String tableName = buildTableName(subPortfolio, loadType);
        String columnName = sanitizeColumnName(headerConfig.getHeaderName());

        // Verificar si la COLUMNA ESPECÍFICA tiene datos no-NULL
        // Solo bloquear eliminación si la columna tiene valores reales, no si solo tiene NULLs
        if (dynamicTableExists(tableName) && columnHasNonNullData(tableName, columnName)) {
            throw new IllegalArgumentException(
                "No se puede eliminar la cabecera '" + headerConfig.getHeaderName() +
                "' porque la columna contiene datos. Debe eliminar los datos primero."
            );
        }

        // Eliminar la columna de la tabla si existe
        if (dynamicTableExists(tableName)) {
            dropColumnFromTable(tableName, headerConfig);
            logger.info("Columna '{}' eliminada de tabla '{}'", columnName, tableName);
        }

        headerConfigurationRepository.delete(headerConfig);
        logger.info("Configuración de cabecera eliminada: ID={}, nombre='{}'", id, headerConfig.getHeaderName());
    }

    @Override
    @Transactional
    public List<HeaderConfiguration> createBulkHeaderConfigurations(Integer subPortfolioId,
                                                                     LoadType loadType,
                                                                     List<HeaderConfigurationData> headers) {
        // Validar que la subcartera existe
        SubPortfolio subPortfolio = subPortfolioRepository.findById(subPortfolioId)
                .orElseThrow(() -> new IllegalArgumentException("Subcartera no encontrada con ID: " + subPortfolioId));

        if (loadType == null) {
            throw new IllegalArgumentException("El tipo de carga es obligatorio");
        }
        if (headers == null || headers.isEmpty()) {
            throw new IllegalArgumentException("Debe incluir al menos una cabecera para crear");
        }

        // Validar el lote completo antes de persistir o alterar la tabla dinámica.
        validateHeadersCanBeCreated(subPortfolio, loadType, headers);

        String tableName = buildTableName(subPortfolio, loadType);
        boolean tableExists = dynamicTableExists(tableName);

        List<HeaderConfiguration> createdConfigs = new ArrayList<>();

        for (HeaderConfigurationData data : headers) {
            HeaderConfiguration headerConfig;

            // Si fieldDefinitionId es 0 o null, es un campo personalizado
            if (data.fieldDefinitionId() == null || data.fieldDefinitionId() == 0) {
                // Campo personalizado - requiere dataType
                if (data.dataType() == null || data.dataType().isBlank()) {
                    throw new IllegalArgumentException("El campo personalizado '" + data.headerName() + "' requiere especificar dataType");
                }

                // Validar que dataType sea válido
                if (!List.of("TEXTO", "NUMERICO", "FECHA", "BOOLEANO").contains(data.dataType().toUpperCase())) {
                    throw new IllegalArgumentException("DataType inválido para campo personalizado: " + data.dataType() + ". Valores válidos: TEXTO, NUMERICO, FECHA, BOOLEANO");
                }

                // Crear configuración de campo personalizado
                headerConfig = new HeaderConfiguration(
                        subPortfolio, data.headerName(), data.dataType().toUpperCase(),
                        data.displayLabel(), data.format(),
                        data.required() != null ? (data.required() ? 1 : 0) : 0, loadType
                );
            } else {
                // Campo vinculado al catálogo
                FieldDefinition fieldDefinition = fieldDefinitionRepository.findById(data.fieldDefinitionId())
                        .orElseThrow(() -> new IllegalArgumentException("Definición de campo no encontrada con ID: " + data.fieldDefinitionId()));

                // Crear configuración vinculada al catálogo
                headerConfig = new HeaderConfiguration(
                        subPortfolio, fieldDefinition, data.headerName(),
                        data.displayLabel(), data.format(),
                        data.required() != null ? (data.required() ? 1 : 0) : 0, loadType
                );
            }

            // Setear campos de transformación
            if (data.sourceField() != null && !data.sourceField().isBlank()) {
                headerConfig.setSourceField(data.sourceField());
            }
            if (data.regexPattern() != null && !data.regexPattern().isBlank()) {
                headerConfig.setRegexPattern(data.regexPattern());
            }

            HeaderConfiguration saved = headerConfigurationRepository.save(headerConfig);
            createdConfigs.add(saved);

            // Si la tabla ya existe, agregar la columna individualmente
            if (tableExists) {
                addColumnToTable(tableName, saved);
                logger.info("Columna '{}' agregada a tabla existente '{}'",
                           sanitizeColumnName(data.headerName()), tableName);
            }
        }

        // Si la tabla NO existía, crearla con todas las columnas
        if (!tableExists) {
            createDynamicTableForSubPortfolio(subPortfolio, loadType, createdConfigs);
        }

        return createdConfigs;
    }

    /**
     * Evita que nombres equivalentes creen configuraciones duplicadas o que dos nombres
     * distintos terminen en la misma columna física tras ser sanitizados para MySQL.
     */
    private void validateHeadersCanBeCreated(SubPortfolio subPortfolio, LoadType loadType,
                                             List<HeaderConfigurationData> headers) {
        List<HeaderConfiguration> existingHeaders = headerConfigurationRepository
                .findBySubPortfolioAndLoadType(subPortfolio, loadType);
        Map<String, String> existingNames = new HashMap<>();
        Map<String, String> existingColumns = new HashMap<>();

        for (HeaderConfiguration existing : existingHeaders) {
            existingNames.put(normalizeHeaderName(existing.getHeaderName()), existing.getHeaderName());
            existingColumns.put(sanitizeColumnName(existing.getHeaderName()), existing.getHeaderName());
        }

        Map<String, String> batchNames = new HashMap<>();
        Map<String, String> batchColumns = new HashMap<>();
        for (HeaderConfigurationData header : headers) {
            if (header == null || header.headerName() == null || header.headerName().trim().isEmpty()) {
                throw new IllegalArgumentException("El nombre de cabecera es obligatorio");
            }

            String headerName = header.headerName().trim();
            String normalizedName = normalizeHeaderName(headerName);
            if (normalizedName.isEmpty()) {
                throw new IllegalArgumentException("El nombre de cabecera '" + headerName + "' no contiene caracteres válidos");
            }
            String columnName = sanitizeColumnName(headerName);

            String existingName = existingNames.get(normalizedName);
            if (existingName != null) {
                throw new IllegalArgumentException("La cabecera '" + headerName + "' duplica la configuración existente '"
                        + existingName + "' para este tipo de carga");
            }
            String existingColumnOwner = existingColumns.get(columnName);
            if (existingColumnOwner != null) {
                throw new IllegalArgumentException("La cabecera '" + headerName + "' genera la columna '" + columnName
                        + "', ya usada por la cabecera existente '" + existingColumnOwner + "'");
            }

            String batchName = batchNames.putIfAbsent(normalizedName, headerName);
            if (batchName != null) {
                throw new IllegalArgumentException("Las cabeceras '" + batchName + "' y '" + headerName
                        + "' son equivalentes dentro del mismo lote");
            }
            String batchColumnOwner = batchColumns.putIfAbsent(columnName, headerName);
            if (batchColumnOwner != null) {
                throw new IllegalArgumentException("Las cabeceras '" + batchColumnOwner + "' y '" + headerName
                        + "' generan la misma columna física '" + columnName + "'");
            }
        }
    }

    /**
     * Crea una tabla dinámica con el formato inq_car_sub basada en las configuraciones de cabecera
     */
    private void createDynamicTableForSubPortfolio(SubPortfolio subPortfolio, LoadType loadType, List<HeaderConfiguration> headers) {
        String tableName = buildTableName(subPortfolio, loadType);

        logger.info("Creando tabla dinámica: {} (Tipo de carga: {})", tableName, loadType.getDisplayName());

        // Construir DDL para crear la tabla
        StringBuilder ddl = new StringBuilder();
        ddl.append("CREATE TABLE IF NOT EXISTS ").append(tableName).append(" (\n");
        ddl.append("  id INTEGER NOT NULL AUTO_INCREMENT,\n");

        // Identificar columnas de identificación para crear índices
        String identityColumnName = null;

        // Agregar columnas dinámicas basadas en las configuraciones
        for (HeaderConfiguration header : headers) {
            String columnName = sanitizeColumnName(header.getHeaderName());
            String dataType = header.getDataType();
            String format = header.getFormat();
            String sqlType = mapDataTypeToSQL(dataType, format);

            ddl.append("  ").append(columnName).append(" ").append(sqlType).append(",\n");

            // Detectar columna de identificación para índice
            if (identityColumnName == null && isIdentityColumn(header)) {
                identityColumnName = columnName;
            }
        }

        ddl.append("  PRIMARY KEY (id)\n");
        ddl.append(") ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_unicode_ci");

        try {
            jdbcTemplate.execute(ddl.toString());
            logger.info("✅ Tabla {} creada exitosamente con {} columnas", tableName, headers.size());

            // Crear índice en la columna de identificación si se encontró
            if (identityColumnName != null) {
                createIndexOnIdentityColumn(tableName, identityColumnName);
            }

        } catch (Exception e) {
            logger.error("Error al crear tabla {}: {}", tableName, e.getMessage(), e);
            throw new RuntimeException("Error al crear tabla dinámica: " + tableName, e);
        }
    }

    /**
     * Verifica si una cabecera corresponde a un campo de identificación
     */
    private boolean isIdentityColumn(HeaderConfiguration header) {
        // Lista de nombres de campos que son identificadores
        List<String> identityFieldCodes = List.of(
            "identity_code", "codigo_identificacion", "cod_cli",
            "documento", "dni", "ruc", "num_documento", "customer_id", "id_cliente"
        );

        // Verificar por fieldCode del FieldDefinition
        if (header.getFieldDefinition() != null && header.getFieldDefinition().getFieldCode() != null) {
            String fieldCode = header.getFieldDefinition().getFieldCode().toLowerCase();
            if (identityFieldCodes.contains(fieldCode)) {
                return true;
            }
        }

        // Verificar por nombre de cabecera
        String headerName = normalizeHeaderName(header.getHeaderName());
        for (String identityName : identityFieldCodes) {
            if (headerName.contains(identityName.replace("_", ""))) {
                return true;
            }
        }

        return false;
    }

    /**
     * Crea un índice en la columna de identificación para optimizar búsquedas y actualizaciones
     */
    private void createIndexOnIdentityColumn(String tableName, String columnName) {
        String indexName = "idx_" + tableName.replace(".", "_") + "_" + columnName;
        // Limitar nombre del índice a 64 caracteres (límite de MySQL)
        if (indexName.length() > 64) {
            indexName = indexName.substring(0, 64);
        }

        String createIndexSql = "CREATE INDEX " + indexName + " ON " + tableName + " (" + columnName + ")";

        try {
            jdbcTemplate.execute(createIndexSql);
            logger.info("✅ Índice {} creado en columna {} de tabla {}", indexName, columnName, tableName);
        } catch (Exception e) {
            // El índice puede ya existir si la tabla fue recreada
            if (e.getMessage() != null && e.getMessage().contains("Duplicate key name")) {
                logger.info("ℹ️ El índice {} ya existe en tabla {}", indexName, tableName);
            } else {
                logger.warn("⚠️ No se pudo crear índice {} en tabla {}: {}", indexName, tableName, e.getMessage());
            }
        }
    }

    /**
     * Nombres de columna ya sanitizados. La carga diaria los pide por cada celda del archivo y cada cálculo encadena
     * varias regex: sin guardarlos, una cartera de 150 columnas tarda minutos.
     */
    private final Map<String, String> columnasSanitizadas = new java.util.concurrent.ConcurrentHashMap<>();

    /**
     * Sanitiza el nombre de la columna eliminando caracteres especiales
     * Usa SqlSanitizer para prevenir SQL injection
     */
    private String sanitizeColumnName(String headerName) {
        if (headerName == null) {
            return SqlSanitizer.headerToColumnName(null);
        }
        return columnasSanitizadas.computeIfAbsent(headerName, SqlSanitizer::headerToColumnName);
    }

    /**
     * La sincronización de clientes busca por código de identificación. Si la carga diaria se enlazó
     * por otra columna (en Interbank, el CJ de cada deuda), los valores de enlace se traducen a los
     * códigos de identificación de sus filas; sin esto la sincronización casi no encuentra clientes.
     */
    private Set<String> codigosDeIdentificacion(String tableInicial, List<HeaderConfiguration> headersInicial,
                                                String sanitizedLinkField, Set<String> valoresEnlace) {
        String columnaCodigo = columnaCodigoCliente(headersInicial);
        if (columnaCodigo == null || columnaCodigo.equalsIgnoreCase(sanitizedLinkField) || valoresEnlace.isEmpty()) {
            return valoresEnlace;
        }

        Set<String> codigos = new HashSet<>();
        List<String> valores = new ArrayList<>(valoresEnlace);
        for (int i = 0; i < valores.size(); i += 1000) {
            List<String> lote = valores.subList(i, Math.min(i + 1000, valores.size()));
            String sql = "SELECT DISTINCT `" + columnaCodigo + "` FROM `" + tableInicial + "` WHERE `" + sanitizedLinkField
                    + "` IN (" + String.join(",", Collections.nCopies(lote.size(), "?")) + ")";
            codigos.addAll(jdbcTemplate.queryForList(sql, String.class, lote.toArray()));
        }
        codigos.remove(null);
        logger.info("🔗 {} valores de enlace ({}) corresponden a {} códigos de identificación ({})",
                valores.size(), sanitizedLinkField, codigos.size(), columnaCodigo);
        return codigos;
    }

    /**
     * Valida y sanitiza un nombre de tabla
     * @throws IllegalArgumentException si el nombre es inválido
     */
    private String validateAndSanitizeTableName(String tableName) {
        return SqlSanitizer.sanitizeTableName(tableName);
    }

    /**
     * Mapea el tipo de dato de FieldDefinition a tipo SQL
     * Si se proporciona un formato personalizado, lo valida y lo usa
     * Si no hay formato, usa valores por defecto
     */
    private String mapDataTypeToSQL(String dataType, String format) {
        String dataTypeUpper = dataType.toUpperCase();

        // Si no hay formato personalizado, usar valores por defecto
        if (format == null || format.trim().isEmpty()) {
            return switch (dataTypeUpper) {
                case "TEXTO" -> "VARCHAR(255)";
                case "NUMERICO" -> "DECIMAL(18,2)";
                case "FECHA" -> "DATE";
                case "BOOLEANO", "BOOLEAN" -> "BIT";
                default -> "VARCHAR(255)";
            };
        }

        // Validar y usar formato personalizado
        String formatUpper = format.trim().toUpperCase();

        switch (dataTypeUpper) {
            case "TEXTO":
                // Para TEXTO, el formato debe ser VARCHAR(n) o TEXT
                if (formatUpper.matches("VARCHAR\\(\\d+\\)") || formatUpper.equals("TEXT") ||
                    formatUpper.equals("MEDIUMTEXT") || formatUpper.equals("LONGTEXT")) {
                    return formatUpper;
                }
                throw new IllegalArgumentException(
                    "Formato inválido para tipo TEXTO: '" + format + "'. " +
                    "Formatos válidos: VARCHAR(n), TEXT, MEDIUMTEXT, LONGTEXT"
                );

            case "NUMERICO":
                // Para NUMERICO, el formato debe ser un tipo numérico SQL válido
                if (formatUpper.matches("INT(EGER)?") ||
                    formatUpper.matches("TINYINT") ||
                    formatUpper.matches("SMALLINT") ||
                    formatUpper.matches("MEDIUMINT") ||
                    formatUpper.matches("BIGINT") ||
                    formatUpper.matches("DECIMAL\\(\\d+,\\d+\\)") ||
                    formatUpper.matches("NUMERIC\\(\\d+,\\d+\\)") ||
                    formatUpper.matches("FLOAT") ||
                    formatUpper.matches("DOUBLE")) {
                    return formatUpper;
                }
                throw new IllegalArgumentException(
                    "Formato inválido para tipo NUMERICO: '" + format + "'. " +
                    "Formatos válidos: INT, TINYINT, SMALLINT, MEDIUMINT, BIGINT, DECIMAL(p,s), NUMERIC(p,s), FLOAT, DOUBLE"
                );

            case "FECHA":
                // Para FECHA, el formato NO debe ser un tipo SQL, sino un patrón de fecha
                // El tipo SQL siempre será DATE, DATETIME o TIMESTAMP
                // Si el formato parece un tipo SQL de fecha, usarlo
                if (formatUpper.equals("DATE") || formatUpper.equals("DATETIME") ||
                    formatUpper.matches("DATETIME\\(\\d+\\)") || formatUpper.equals("TIMESTAMP") ||
                    formatUpper.matches("TIMESTAMP\\(\\d+\\)")) {
                    return formatUpper;
                }
                // Si el formato parece un patrón de fecha (dd/MM/yyyy, etc.), usar DATE por defecto
                // y el formato se usará solo para parsear
                if (formatUpper.contains("DD") || formatUpper.contains("MM") ||
                    formatUpper.contains("YYYY") || formatUpper.contains("HH") ||
                    formatUpper.contains("/") || formatUpper.contains("-")) {
                    return "DATE"; // Patrón de fecha, no tipo SQL
                }
                throw new IllegalArgumentException(
                    "Formato inválido para tipo FECHA: '" + format + "'. " +
                    "Formatos válidos: DATE, DATETIME, DATETIME(n), TIMESTAMP, TIMESTAMP(n) o patrones de fecha como 'dd/MM/yyyy'"
                );

            case "BOOLEANO":
            case "BOOLEAN":
                // Para BOOLEANO, el formato puede ser BIT o TINYINT
                if (formatUpper.equals("BIT") || formatUpper.equals("TINYINT") ||
                    formatUpper.equals("BOOLEAN")) {
                    return formatUpper.equals("BOOLEAN") ? "BIT" : formatUpper;
                }
                return "BIT"; // Default para booleano

            default:
                return "VARCHAR(255)";
        }
    }

    @Override
    @Transactional
    public void deleteAllBySubPortfolioAndLoadType(Integer subPortfolioId, LoadType loadType) {
        SubPortfolio subPortfolio = subPortfolioRepository.findById(subPortfolioId)
                .orElseThrow(() -> new IllegalArgumentException("Subcartera no encontrada con ID: " + subPortfolioId));

        String tableName = buildTableName(subPortfolio, loadType);

        // Verificar si la tabla tiene datos reales (no solo NULLs)
        // Solo bloquear si hay datos reales en la tabla
        if (dynamicTableExists(tableName) && tableHasAnyNonNullData(tableName)) {
            throw new IllegalArgumentException(
                "No se pueden eliminar las configuraciones porque la tabla '" + tableName +
                "' ya contiene datos. Debe eliminar los datos primero."
            );
        }

        // Eliminar la tabla dinámica completa si existe
        if (dynamicTableExists(tableName)) {
            dropDynamicTable(tableName);
            logger.info("Tabla dinámica '{}' eliminada", tableName);
        }

        headerConfigurationRepository.deleteBySubPortfolioAndLoadType(subPortfolio, loadType);
        logger.info("Configuraciones de cabeceras eliminadas para subPortfolioId={}, loadType={}",
                   subPortfolioId, loadType);
    }

    /**
     * Construye el nombre de la tabla dinámica basado en la subcartera
     * @deprecated Use buildTableName(SubPortfolio, LoadType) instead
     */
    @Deprecated
    private String buildTableName(SubPortfolio subPortfolio) {
        // Default to ACTUALIZACION for backward compatibility
        return buildTableName(subPortfolio, LoadType.ACTUALIZACION);
    }

    /**
     * Construye el nombre de la tabla dinámica basado en la subcartera y el tipo de carga
     * INICIAL: <codproveedor>_<codcartera>_<codsubcartera> (sin prefijo) - tabla maestra de trabajo
     * ACTUALIZACION: ini_<codproveedor>_<codcartera>_<codsubcartera> - histórico diario
     */
    private String buildTableName(SubPortfolio subPortfolio, LoadType loadType) {
        String tenantCode = subPortfolio.getPortfolio().getTenant().getTenantCode().toLowerCase();
        String portfolioCode = subPortfolio.getPortfolio().getPortfolioCode().toLowerCase();
        String subPortfolioCode = subPortfolio.getSubPortfolioCode().toLowerCase();
        String baseName = tenantCode + "_" + portfolioCode + "_" + subPortfolioCode;

        // Aplicar el prefijo según el tipo de carga
        return loadType.getTablePrefix() + baseName;
    }

    /**
     * Verifica si una tabla dinámica existe
     */
    private boolean dynamicTableExists(String tableName) {
        try {
            String sql = "SELECT COUNT(*) FROM information_schema.tables WHERE table_schema = DATABASE() AND table_name = ?";
            Integer count = jdbcTemplate.queryForObject(sql, Integer.class, tableName);
            return count != null && count > 0;
        } catch (Exception e) {
            logger.error("Error al verificar existencia de tabla {}: {}", tableName, e.getMessage());
            return false;
        }
    }

    /**
     * Verifica si una tabla tiene datos
     */
    private boolean hasDataInTable(String tableName) {
        try {
            String safeTableName = validateAndSanitizeTableName(tableName);
            String sql = "SELECT COUNT(*) FROM " + safeTableName;
            Integer count = jdbcTemplate.queryForObject(sql, Integer.class);
            return count != null && count > 0;
        } catch (Exception e) {
            logger.error("Error al verificar datos en tabla {}: {}", tableName, e.getMessage(), e);
            return false;
        }
    }

    /**
     * Verifica si una columna específica tiene datos no-NULL
     * Retorna true si hay al menos un valor no-NULL en la columna
     */
    private boolean columnHasNonNullData(String tableName, String columnName) {
        try {
            String safeTableName = validateAndSanitizeTableName(tableName);
            String safeColumnName = sanitizeColumnName(columnName);

            // Verificar primero si la columna existe en la tabla (usando parámetros preparados)
            String checkColumnSql = "SELECT COUNT(*) FROM information_schema.columns " +
                                   "WHERE table_schema = DATABASE() AND table_name = ? AND column_name = ?";
            Integer columnExists = jdbcTemplate.queryForObject(checkColumnSql, Integer.class, safeTableName, safeColumnName);

            if (columnExists == null || columnExists == 0) {
                logger.warn("La columna '{}' no existe en la tabla '{}'", safeColumnName, safeTableName);
                return false; // Si la columna no existe, no tiene datos
            }

            // Contar registros donde la columna tiene valor no-NULL
            String sql = "SELECT COUNT(*) FROM " + safeTableName + " WHERE " + safeColumnName + " IS NOT NULL";
            Integer count = jdbcTemplate.queryForObject(sql, Integer.class);
            boolean hasData = count != null && count > 0;

            logger.debug("Columna '{}' en tabla '{}': {} registros con datos no-NULL",
                        safeColumnName, safeTableName, count);

            return hasData;
        } catch (Exception e) {
            logger.error("Error al verificar datos en columna '{}' de tabla '{}': {}",
                        columnName, tableName, e.getMessage(), e);
            // En caso de error, asumir que tiene datos para evitar pérdida accidental
            return true;
        }
    }

    /**
     * Verifica si una tabla tiene datos no-NULL en alguna de sus columnas (excluyendo el ID)
     * Retorna true si hay al menos un valor no-NULL en alguna columna de datos
     */
    private boolean tableHasAnyNonNullData(String tableName) {
        try {
            // Primero verificar si hay filas en la tabla
            if (!hasDataInTable(tableName)) {
                return false;
            }

            // Obtener todas las columnas de la tabla excepto 'id'
            String getColumnsSql = "SELECT column_name FROM information_schema.columns " +
                                  "WHERE table_schema = DATABASE() AND table_name = ? AND column_name != 'id'";
            List<String> columns = jdbcTemplate.queryForList(getColumnsSql, String.class, tableName);

            if (columns.isEmpty()) {
                return false;
            }

            // Verificar si alguna columna tiene datos no-NULL
            for (String column : columns) {
                if (columnHasNonNullData(tableName, column)) {
                    logger.debug("Columna '{}' tiene datos no-NULL en tabla '{}'", column, tableName);
                    return true;
                }
            }

            logger.debug("Tabla '{}' tiene {} filas pero todas las columnas tienen solo NULLs", tableName, columns.size());
            return false;

        } catch (Exception e) {
            logger.error("Error al verificar datos no-NULL en tabla '{}': {}", tableName, e.getMessage());
            // En caso de error, asumir que tiene datos para evitar pérdida accidental
            return true;
        }
    }

    /**
     * Agrega una columna a una tabla existente
     */
    private void addColumnToTable(String tableName, HeaderConfiguration header) {
        String columnName = sanitizeColumnName(header.getHeaderName());
        String dataType = header.getDataType();
        String format = header.getFormat();
        String sqlType = mapDataTypeToSQL(dataType, format);

        try {
            String sql = "ALTER TABLE " + tableName + " ADD COLUMN " + columnName + " " + sqlType;
            jdbcTemplate.execute(sql);
            logger.info("Columna {} agregada a tabla {}", columnName, tableName);
        } catch (Exception e) {
            logger.error("Error al agregar columna {} a tabla {}: {}", columnName, tableName, e.getMessage(), e);
            throw new RuntimeException("Error al agregar columna a la tabla: " + tableName, e);
        }
    }

    /**
     * Elimina una columna de una tabla existente
     */
    private void dropColumnFromTable(String tableName, HeaderConfiguration header) {
        String columnName = sanitizeColumnName(header.getHeaderName());

        try {
            String sql = "ALTER TABLE " + tableName + " DROP COLUMN " + columnName;
            jdbcTemplate.execute(sql);
            logger.info("Columna {} eliminada de tabla {}", columnName, tableName);
        } catch (Exception e) {
            logger.error("Error al eliminar columna {} de tabla {}: {}", columnName, tableName, e.getMessage(), e);
            throw new RuntimeException("Error al eliminar columna de la tabla: " + tableName, e);
        }
    }

    /**
     * Elimina una tabla dinámica completa
     */
    private void dropDynamicTable(String tableName) {
        try {
            String sql = "DROP TABLE IF EXISTS " + tableName;
            jdbcTemplate.execute(sql);
            logger.info("Tabla {} eliminada exitosamente", tableName);
        } catch (Exception e) {
            logger.error("Error al eliminar tabla {}: {}", tableName, e.getMessage(), e);
            throw new RuntimeException("Error al eliminar la tabla: " + tableName, e);
        }
    }

    @Override
    @Transactional
    public Map<String, Object> importDataToTable(Integer subPortfolioId, LoadType loadType, List<Map<String, Object>> data) {
        // Motor SP (set-based) detrás del flag. El camino legacy (abajo) queda intacto.
        if ("sp".equalsIgnoreCase(importEngine)) {
            return importDataToTableViaSp(subPortfolioId, loadType, data);
        }

        // Validar que la subcartera existe
        SubPortfolio subPortfolio = subPortfolioRepository.findById(subPortfolioId)
                .orElseThrow(() -> new IllegalArgumentException("Subcartera no encontrada con ID: " + subPortfolioId));

        String tableName = buildTableName(subPortfolio, loadType);

        // Verificar que la tabla existe
        if (!dynamicTableExists(tableName)) {
            throw new IllegalArgumentException("La tabla dinámica no existe para esta subcartera y tipo de carga. Debe configurar las cabeceras primero.");
        }

	// Obtener las configuraciones de cabeceras filtradas por tipo de carga
        List<HeaderConfiguration> allHeaders = headerConfigurationRepository.findBySubPortfolioAndLoadType(subPortfolio, loadType);
        if (allHeaders.isEmpty()) {
            throw new IllegalArgumentException("No hay cabeceras configuradas para esta subcartera y tipo de carga.");
        }

        Set<String> excelColumns = data.stream()
        .filter(Objects::nonNull)
        .flatMap(row -> row.keySet().stream())
        .filter(Objects::nonNull)
        .map(this::normalizeHeaderName)
        .collect(Collectors.toSet());


        List<HeaderConfiguration> headers = allHeaders.stream()
            .filter( h -> {
                // En carga inicial, los booleanos opcionales ausentes se insertan como 0.
                if (loadType == LoadType.INICIAL && isOptionalBooleanHeader(h)) {
                    return true;
                }
                if (h.getSourceField() != null && !h.getSourceField().isBlank()) {
                    return origenEnArchivo(excelColumns, h.getSourceField());
                } 
                if (excelColumns.contains(normalizeHeaderName(h.getHeaderName()))){
                    return true;
                }

                if (h.getAliases() != null){
                    for (var alias : h.getAliases()) {
                        if (excelColumns.contains(normalizeHeaderName(alias.getAlias()))) {
                            return true;
                        }
                    }
                }
                return false;
            })
            .collect(Collectors.toList());
        
        if (headers.isEmpty()) {
            throw new IllegalArgumentException("Ninguna de las cabeceras configuradas coincide con las columnas del archivo. Verifique los nombres de las columnas y las configuraciones de cabecera.");
        }

        logger.info("Caberas a importar: {} de {} configuradas. Columnas en Excel: {}",
                    headers.size(), allHeaders.size(), excelColumns.size());
	

        // ========== BUSCAR CAMPO DE IDENTIFICACIÓN PARA UPSERT ==========
        // Buscar columnas de identificación: identity_code o nombre_cliente
        String identityColumnName = findIdentityColumn(headers, "identity_code", "codigo_identificacion", "cod_cli");
        String nameColumnName = findIdentityColumn(headers, "nombre_cliente", "nombre_completo", "full_name");

        logger.info("📋 Columnas para UPSERT - Identity: {}, Name: {}", identityColumnName, nameColumnName);

        // ========== CARGAR IDs EXISTENTES EN MEMORIA ==========
        Map<String, Integer> existingIdentityCodes = new HashMap<>();
        Map<String, Integer> existingNames = new HashMap<>();

        if (identityColumnName != null && columnExists(tableName, identityColumnName)) {
            existingIdentityCodes = loadExistingIdentifiers(tableName, identityColumnName);
            logger.info("📊 {} registros existentes cargados por identity_code", existingIdentityCodes.size());
        }

        if (nameColumnName != null && columnExists(tableName, nameColumnName)) {
            existingNames = loadExistingIdentifiers(tableName, nameColumnName);
            logger.info("📊 {} registros existentes cargados por nombre", existingNames.size());
        }

        // ========== PREPARAR Y CLASIFICAR FILAS ==========
        List<PreparedRowDataWithId> rowsToInsert = new ArrayList<>();
        List<PreparedRowDataWithId> rowsToUpdate = new ArrayList<>();
        List<String> errors = new ArrayList<>();
        int failedRows = 0;

        logger.info("📦 Preparando {} filas para UPSERT...", data.size());

        for (int i = 0; i < data.size(); i++) {
            Map<String, Object> row = data.get(i);
            try {
                PreparedRowData preparedRow = prepareRowData(row, headers, loadType, i + 1);

                // Extraer valores de identificación del row original
                String identityValue = extractIdentityValue(row, headers, identityColumnName);
                String nameValue = extractIdentityValue(row, headers, nameColumnName);

                // Buscar si existe el registro
                Integer existingId = null;

                // Primero buscar por identity_code (más preciso)
                if (identityValue != null && !identityValue.trim().isEmpty()) {
                    existingId = existingIdentityCodes.get(identityValue.toLowerCase().trim());
                }

                // Si no se encuentra, buscar por nombre
                if (existingId == null && nameValue != null && !nameValue.trim().isEmpty()) {
                    existingId = existingNames.get(nameValue.toLowerCase().trim());
                }

                PreparedRowDataWithId rowWithId = new PreparedRowDataWithId(
                    preparedRow.rowNumber, preparedRow.values, existingId, identityValue, nameValue
                );

                if (existingId != null) {
                    rowsToUpdate.add(rowWithId);
                } else {
                    rowsToInsert.add(rowWithId);
                }

            } catch (Exception e) {
                failedRows++;
                errors.add("Fila " + (i + 1) + ": " + e.getMessage());
                if (logger.isDebugEnabled()) {
                    logger.debug("Error al validar fila {}: {}", i + 1, e.getMessage());
                }
            }
        }

        logger.info("✅ Clasificación: {} para INSERT, {} para UPDATE, {} con errores",
                   rowsToInsert.size(), rowsToUpdate.size(), failedRows);

        int insertedRows = 0;
        int updatedRows = 0;

        // ========== PREPARAR SQL DE INSERT Y UPDATE (una sola vez) ==========
        // SQL INSERT
        StringBuilder insertColumns = new StringBuilder();
        StringBuilder insertPlaceholders = new StringBuilder();
        boolean firstCol = true;
        for (HeaderConfiguration header : headers) {
            String columnName = sanitizeColumnName(header.getHeaderName());
            if (firstCol) {
                insertColumns.append(columnName);
                insertPlaceholders.append("?");
                firstCol = false;
            } else {
                insertColumns.append(", ").append(columnName);
                insertPlaceholders.append(", ?");
            }
        }
        String insertSql = "INSERT INTO " + tableName + " (" + insertColumns + ") VALUES (" + insertPlaceholders + ")";

        // SQL UPDATE (por ID)
        StringBuilder updateSetClause = new StringBuilder();
        firstCol = true;
        for (HeaderConfiguration header : headers) {
            String columnName = sanitizeColumnName(header.getHeaderName());
            if (firstCol) {
                updateSetClause.append(columnName).append(" = ?");
                firstCol = false;
            } else {
                updateSetClause.append(", ").append(columnName).append(" = ?");
            }
        }
        String updateSql = "UPDATE " + tableName + " SET " + updateSetClause + " WHERE id = ?";

        // ========== FASE 1: INSERT para registros nuevos (sin batches) ==========
        if (!rowsToInsert.isEmpty()) {
            logger.info("➕ Insertando {} registros nuevos...", rowsToInsert.size());
            for (PreparedRowDataWithId rowData : rowsToInsert) {
                try {
                    Object[] args = rowData.getValues().toArray();
                    int affected = jdbcTemplate.update(insertSql, args);
                    if (affected > 0) {
                        insertedRows++;
                    }
                } catch (Exception e) {
                    failedRows++;
                    errors.add("Fila " + rowData.getRowNumber() + " (INSERT): " + e.getMessage());
                    if (logger.isDebugEnabled()) {
                        logger.debug("Error en INSERT fila {}: {}", rowData.getRowNumber(), e.getMessage());
                    }
                }
            }
            logger.info("✅ INSERT completado: {} filas insertadas", insertedRows);
        }

        // ========== FASE 2: UPDATE para registros existentes (sin batches) ==========
        if (!rowsToUpdate.isEmpty()) {
            logger.info("🔄 Actualizando {} registros existentes...", rowsToUpdate.size());
            for (PreparedRowDataWithId rowData : rowsToUpdate) {
                try {
                    List<Object> valuesList = new ArrayList<>(rowData.getValues());
                    valuesList.add(rowData.getExistingId()); // WHERE id = ?
                    Object[] args = valuesList.toArray();
                    int affected = jdbcTemplate.update(updateSql, args);
                    if (affected > 0) {
                        updatedRows++;
                    }
                } catch (Exception e) {
                    failedRows++;
                    errors.add("Fila " + rowData.getRowNumber() + " (UPDATE): " + e.getMessage());
                    if (logger.isDebugEnabled()) {
                        logger.debug("Error en UPDATE fila {}: {}", rowData.getRowNumber(), e.getMessage());
                    }
                }
            }
            logger.info("✅ UPDATE completado: {} filas actualizadas", updatedRows);
        }

        // Preparar respuesta
        Map<String, Object> result = new HashMap<>();
        result.put("totalRows", data.size());
        result.put("insertedRows", insertedRows);
        result.put("updatedRows", updatedRows);
        result.put("failedRows", failedRows);
        result.put("tableName", tableName);

        if (!errors.isEmpty()) {
            result.put("errors", errors.size() > 20 ? errors.subList(0, 20) : errors);
            if (errors.size() > 20) {
                result.put("totalErrors", errors.size());
            }
        }

        logger.info("📊 Importación completada: {} insertadas, {} actualizadas, {} fallidas",
                   insertedRows, updatedRows, failedRows);

        // 🔄 Sincronizar clientes desde la tabla dinámica a la tabla clientes
        // SOLO sincronizar si el tipo de carga es INICIAL (la tabla maestra)
        // Para ACTUALIZACION, la sincronización se maneja en importDailyData() desde INICIAL
        if ((insertedRows > 0 || updatedRows > 0) && loadType == LoadType.INICIAL) {
            logger.info("🔄 Iniciando sincronización de clientes para SubPortfolio ID: {}, LoadType: {}", subPortfolioId, loadType);
            try {
                CustomerSyncService.SyncResult syncResult = customerSyncService.syncCustomersFromSubPortfolio(subPortfolioId.longValue(), loadType);
                logger.info("✅ Sincronización completada: {} clientes creados, {} actualizados",
                        syncResult.getCustomersCreated(), syncResult.getCustomersUpdated());

                reapplyInvalidPhoneContactInactivation(subPortfolio);

                result.put("syncCustomersCreated", syncResult.getCustomersCreated());
                result.put("syncCustomersUpdated", syncResult.getCustomersUpdated());
                if (syncResult.hasErrors()) {
                    result.put("syncErrors", syncResult.getErrors());
                }
            } catch (Exception e) {
                logger.error("❌ Error en sincronización de clientes: {}", e.getMessage(), e);
                result.put("syncError", "Error al sincronizar clientes: " + e.getMessage());
            }
        } else if (loadType == LoadType.ACTUALIZACION) {
            logger.info("⏭️ Omitiendo sincronización de clientes para ACTUALIZACION (se sincroniza desde INICIAL)");
        }

        if ((insertedRows > 0 || updatedRows > 0) && loadType == LoadType.INICIAL) {
            ajustarEstadoClientes(subPortfolioId, tableName, allHeaders, result);
            darEstadoInicial(subPortfolio, tableName, result);
        }

        return result;
    }

    /**
     * Variante de importDataToTable que escribe vía tabla staging + stored procedure
     * sp_importar_upsert (set-based) en lugar del bucle fila-por-fila.
     *
     * Java conserva TODA la preparación (resolución de cabeceras, regex, conversión/validación
     * de tipos, obligatorios y el matching identity->nombre que produce __existing_id). El SP
     * solo ejecuta el UPDATE/INSERT masivo. Las filas inválidas se cuentan en failedRows y NO
     * llegan al SP. Activado por app.import.engine=sp.
     *
     * Atomicidad: la staging es TEMPORARY (CREATE/DROP TEMPORARY no provocan commit implícito),
     * por lo que los writes del SP y el sync de clientes quedan dentro de la @Transactional y
     * revierten juntos ante un fallo (validado contra QAS con ROLLBACK).
     */
    private Map<String, Object> importDataToTableViaSp(Integer subPortfolioId, LoadType loadType, List<Map<String, Object>> data) {
        SubPortfolio subPortfolio = subPortfolioRepository.findById(subPortfolioId)
                .orElseThrow(() -> new IllegalArgumentException("Subcartera no encontrada con ID: " + subPortfolioId));

        String tableName = buildTableName(subPortfolio, loadType);

        if (!dynamicTableExists(tableName)) {
            throw new IllegalArgumentException("La tabla dinámica no existe para esta subcartera y tipo de carga. Debe configurar las cabeceras primero.");
        }

        List<HeaderConfiguration> allHeaders = headerConfigurationRepository.findBySubPortfolioAndLoadType(subPortfolio, loadType);
        if (allHeaders.isEmpty()) {
            throw new IllegalArgumentException("No hay cabeceras configuradas para esta subcartera y tipo de carga.");
        }

        Set<String> excelColumns = data.stream()
                .filter(Objects::nonNull)
                .flatMap(row -> row.keySet().stream())
                .filter(Objects::nonNull)
                .map(this::normalizeHeaderName)
                .collect(Collectors.toSet());

        List<HeaderConfiguration> headers = allHeaders.stream()
                .filter(h -> {
                    // En carga inicial, los booleanos opcionales ausentes se insertan como 0.
                    if (loadType == LoadType.INICIAL && isOptionalBooleanHeader(h)) {
                        return true;
                    }
                    if (h.getSourceField() != null && !h.getSourceField().isBlank()) {
                        return origenEnArchivo(excelColumns, h.getSourceField());
                    }
                    if (excelColumns.contains(normalizeHeaderName(h.getHeaderName()))) {
                        return true;
                    }
                    if (h.getAliases() != null) {
                        for (var alias : h.getAliases()) {
                            if (excelColumns.contains(normalizeHeaderName(alias.getAlias()))) {
                                return true;
                            }
                        }
                    }
                    return false;
                })
                .collect(Collectors.toList());

        if (headers.isEmpty()) {
            throw new IllegalArgumentException("Ninguna de las cabeceras configuradas coincide con las columnas del archivo. Verifique los nombres de las columnas y las configuraciones de cabecera.");
        }

        // Matching identity->nombre (idéntico al legacy): Java decide insert vs update.
        String identityColumnName = findIdentityColumn(headers, "identity_code", "codigo_identificacion", "cod_cli");
        String nameColumnName = findIdentityColumn(headers, "nombre_cliente", "nombre_completo", "full_name");

        // En una subcartera de una fila por deuda la fila existente se identifica solo por el identificador de deuda:
        // por código o por nombre, el segundo producto de un cliente pisaría al primero.
        HistorialCarteraService.ColumnasCartera columnasCartera =
                loadType == LoadType.INICIAL ? columnasCartera(allHeaders) : null;
        if (columnasCartera != null) {
            identityColumnName = columnasCartera.cj();
            nameColumnName = null;
        }

        Map<String, Integer> existingIdentityCodes = new HashMap<>();
        Map<String, Integer> existingNames = new HashMap<>();
        if (identityColumnName != null && columnExists(tableName, identityColumnName)) {
            existingIdentityCodes = loadExistingIdentifiers(tableName, identityColumnName);
        }
        if (nameColumnName != null && columnExists(tableName, nameColumnName)) {
            existingNames = loadExistingIdentifiers(tableName, nameColumnName);
        }

        List<PreparedRowDataWithId> preparedRows = new ArrayList<>();
        List<String> errors = new ArrayList<>();
        int failedRows = 0;

        for (int i = 0; i < data.size(); i++) {
            Map<String, Object> row = data.get(i);
            try {
                PreparedRowData preparedRow = prepareRowData(row, headers, loadType, i + 1);
                String identityValue = extractIdentityValue(row, headers, identityColumnName);
                String nameValue = extractIdentityValue(row, headers, nameColumnName);

                Integer existingId = null;
                if (identityValue != null && !identityValue.trim().isEmpty()) {
                    existingId = existingIdentityCodes.get(identityValue.toLowerCase().trim());
                }
                if (existingId == null && nameValue != null && !nameValue.trim().isEmpty()) {
                    existingId = existingNames.get(nameValue.toLowerCase().trim());
                }

                preparedRows.add(new PreparedRowDataWithId(
                        preparedRow.rowNumber, preparedRow.values, existingId, identityValue, nameValue));
            } catch (Exception e) {
                failedRows++;
                errors.add("Fila " + (i + 1) + ": " + e.getMessage());
            }
        }

        int insertedRows = 0;
        int updatedRows = 0;

        if (!preparedRows.isEmpty()) {
            final String staging = "stg_" + tableName + "_"
                    + UUID.randomUUID().toString().replace("-", "").substring(0, 8);
            try {
                // Colación y tipos REALES del destino: la staging los hereda para que el JOIN del SP
                // no choque por mezcla de colaciones (unicode_ci vs 0900_ai_ci).
                String collation = jdbcTemplate.queryForObject(
                        "SELECT table_collation FROM information_schema.tables WHERE table_schema = DATABASE() AND table_name = ?",
                        String.class, tableName);
                if (collation == null) collation = "utf8mb4_unicode_ci";
                String charset = collation.contains("_") ? collation.substring(0, collation.indexOf('_')) : "utf8mb4";

                Map<String, String> destColTypes = new HashMap<>();
                jdbcTemplate.query(
                        "SELECT LOWER(column_name) cn, column_type ct FROM information_schema.columns WHERE table_schema = DATABASE() AND table_name = ?",
                        rs -> { destColTypes.put(rs.getString("cn"), rs.getString("ct")); }, tableName);

                // Staging TEMPORARY -> NO provoca commit implícito -> todo el flujo (writes del SP
                // + sync de clientes) queda dentro de la @Transactional de Spring y revierte limpio.
                StringBuilder ddl = new StringBuilder("CREATE TEMPORARY TABLE `").append(staging)
                        .append("` (__row INT NOT NULL, __existing_id BIGINT NULL");
                StringBuilder insertCols = new StringBuilder("__row, __existing_id");
                StringBuilder insertPh = new StringBuilder("?, ?");
                StringBuilder dataCols = new StringBuilder();   // "`a`, `b`" -> p_cols del SP
                StringBuilder setClause = new StringBuilder();  // "d.`a`=s.`a`, ..." -> p_set del SP
                boolean firstCol = true;
                for (HeaderConfiguration h : headers) {
                    String col = sanitizeColumnName(h.getHeaderName());
                    String type = destColTypes.getOrDefault(col.toLowerCase(), mapDataTypeToSQL(h.getDataType(), h.getFormat()));
                    ddl.append(", `").append(col).append("` ").append(type);
                    insertCols.append(", `").append(col).append("`");
                    insertPh.append(", ?");
                    if (!firstCol) { dataCols.append(", "); setClause.append(", "); }
                    dataCols.append("`").append(col).append("`");
                    setClause.append("d.`").append(col).append("`=s.`").append(col).append("`");
                    firstCol = false;
                }
                ddl.append(", KEY idx_eid (__existing_id)) ENGINE=InnoDB DEFAULT CHARSET=")
                        .append(charset).append(" COLLATE=").append(collation);
                jdbcTemplate.execute(ddl.toString());

                // Poblar staging con batchUpdate (1 round-trip por lote en vez de por fila)
                String stgInsertSql = "INSERT INTO `" + staging + "` (" + insertCols + ") VALUES (" + insertPh + ")";
                List<Object[]> batchArgs = new ArrayList<>(preparedRows.size());
                for (PreparedRowDataWithId r : preparedRows) {
                    List<Object> vals = r.getValues();
                    Object[] args = new Object[vals.size() + 2];
                    args[0] = r.getRowNumber();
                    args[1] = r.getExistingId(); // null -> INSERT ; no-null -> UPDATE
                    for (int k = 0; k < vals.size(); k++) {
                        args[k + 2] = vals.get(k);
                    }
                    batchArgs.add(args);
                }
                jdbcTemplate.batchUpdate(stgInsertSql, batchArgs);

                // CALL sp_importar_upsert(staging, dest, cols, set, OUT inserted, OUT updated)
                final String pCols = dataCols.toString();
                final String pSet = setClause.toString();
                Map<String, Integer> spOut = jdbcTemplate.execute(connection -> {
                    CallableStatement cs = connection.prepareCall("{CALL sp_importar_upsert(?, ?, ?, ?, ?, ?)}");
                    cs.setString(1, staging);
                    cs.setString(2, tableName);
                    cs.setString(3, pCols);
                    cs.setString(4, pSet);
                    cs.registerOutParameter(5, Types.INTEGER);
                    cs.registerOutParameter(6, Types.INTEGER);
                    return cs;
                }, (CallableStatement cs) -> {
                    cs.execute();
                    Map<String, Integer> m = new HashMap<>();
                    m.put("inserted", cs.getInt(5));
                    m.put("updated", cs.getInt(6));
                    return m;
                });
                insertedRows = spOut.get("inserted");
                updatedRows = spOut.get("updated");
            } finally {
                try {
                    jdbcTemplate.execute("DROP TEMPORARY TABLE IF EXISTS `" + staging + "`");
                } catch (Exception e) {
                    logger.warn("No se pudo eliminar la tabla staging {}: {}", staging, e.getMessage());
                }
            }
        }

        logger.info("📊 [SP] Importación completada: {} insertadas, {} actualizadas, {} fallidas",
                insertedRows, updatedRows, failedRows);

        // Resultado: MISMAS claves que el motor legacy (lo consume el frontend).
        Map<String, Object> result = new HashMap<>();
        result.put("totalRows", data.size());
        result.put("insertedRows", insertedRows);
        result.put("updatedRows", updatedRows);
        result.put("failedRows", failedRows);
        result.put("tableName", tableName);
        if (!errors.isEmpty()) {
            result.put("errors", errors.size() > 20 ? errors.subList(0, 20) : errors);
            if (errors.size() > 20) {
                result.put("totalErrors", errors.size());
            }
        }

        // Sincronización de clientes: idéntica al legacy (solo INICIAL).
        if ((insertedRows > 0 || updatedRows > 0) && loadType == LoadType.INICIAL) {
            try {
                CustomerSyncService.SyncResult syncResult =
                        customerSyncService.syncCustomersFromSubPortfolio(subPortfolioId.longValue(), loadType);
                reapplyInvalidPhoneContactInactivation(subPortfolio);
                result.put("syncCustomersCreated", syncResult.getCustomersCreated());
                result.put("syncCustomersUpdated", syncResult.getCustomersUpdated());
                if (syncResult.hasErrors()) {
                    result.put("syncErrors", syncResult.getErrors());
                }
            } catch (Exception e) {
                logger.error("❌ [SP] Error en sincronización de clientes: {}", e.getMessage(), e);
                result.put("syncError", "Error al sincronizar clientes: " + e.getMessage());
            }
        }

        // Altas y retiros de la cartera: después de sincronizar, para que los clientes que llegan ya existan.
        if (columnasCartera != null && (insertedRows > 0 || updatedRows > 0)) {
            List<HistorialCarteraService.FilaArchivo> filas = new ArrayList<>();
            for (Map<String, Object> row : data) {
                filas.add(new HistorialCarteraService.FilaArchivo(
                        valorDeCabecera(row, headers, columnasCartera.cj()),
                        valorDeCabecera(row, headers, columnasCartera.cu()),
                        valorDeCabecera(row, headers, columnasCartera.documento())));
            }
            HistorialCarteraService.Deteccion deteccion = historialCarteraService.registrar(
                    subPortfolioId, tableName, columnasCartera, filas, LocalDate.now());
            historialCarteraService.activar(subPortfolioId, deteccion.codigosAActivar());
            result.put("cartera", deteccion.resumen(insertedRows));
        }

        if ((insertedRows > 0 || updatedRows > 0) && loadType == LoadType.INICIAL) {
            ajustarEstadoClientes(subPortfolioId, tableName, allHeaders, result);
            darEstadoInicial(subPortfolio, tableName, result);
        }

        return result;
    }

    /**
     * En las subcarteras de una fila por cliente (Financiera Oh), deja INACTIVE a los clientes que ya no están en la
     * tabla inicial, con sus contactos de campañas activas bloqueados, y ACTIVE a los que sí. Las de una fila por deuda lo resuelven en HistorialCarteraService.registrar.
     * Si la sincronización de clientes falló no se cambia ningún estado.
     */
    private void ajustarEstadoClientes(Integer subPortfolioId, String tabla, List<HeaderConfiguration> headersInicial,
                                       Map<String, Object> result) {
        if (columnasCartera(headersInicial) != null || result.containsKey("syncError")) {
            return;
        }
        String columnaCodigo = columnaCodigoCliente(headersInicial);
        if (columnaCodigo == null) {
            logger.warn("Estado de clientes, subcartera {}: sin código de identificación enlazado; no se cambia ningún "
                    + "estado", subPortfolioId);
            return;
        }
        result.put("cartera", historialCarteraService.ajustarEstado(subPortfolioId, tabla, columnaCodigo).resumen());
    }

    /** Columna de la tabla inicial enlazada al código de identificación del cliente. Null si no hay ninguna. */
    private String columnaCodigoCliente(List<HeaderConfiguration> headersInicial) {
        return headersInicial.stream()
                .filter(h -> h.getFieldDefinition() != null
                        && "codigo_identificacion".equalsIgnoreCase(h.getFieldDefinition().getFieldCode()))
                .map(h -> sanitizeColumnName(h.getHeaderName()))
                .findFirst()
                .orElse(null);
    }

    /**
     * Retiros y reingresos de la carga diaria en las subcarteras de una fila por cliente (Financiera Oh). Solo si el
     * enlace es el código del cliente y el archivo no es anterior a otra diaria ya cargada: uno atrasado traería la
     * cartera de otro día. Devuelve los códigos que vuelven, para sincronizarlos y activarlos.
     */
    private Set<String> moverCarteraDiaria(Integer subPortfolioId, String tableInicial, String sanitizedLinkField,
                                           String linkField, List<Map<String, Object>> data,
                                           List<HeaderConfiguration> headersInicial,
                                           List<HeaderConfiguration> headersActualizacion,
                                           Map<String, HeaderConfiguration> inicialHeaderMap,
                                           Set<String> columnasArchivo, LocalDate fechaArchivo, Map<String, Object> result) {
        String columnaCodigo = columnaCodigoCliente(headersInicial);
        if (columnaCodigo == null || !columnaCodigo.equalsIgnoreCase(sanitizedLinkField)) {
            logger.warn("Carga diaria subcartera {}: el enlace {} no es el código del cliente ({}); no se registran "
                    + "retiros ni reingresos", subPortfolioId, sanitizedLinkField, columnaCodigo);
            return Set.of();
        }
        LocalDate ultima = ultimaDiariaCargada(subPortfolioId);
        if (ultima != null && fechaArchivo.isBefore(ultima)) {
            String advertencia = "El archivo es del " + fechaArchivo + " y ya se cargó el del " + ultima
                    + ". Se actualizaron los datos, pero no se retiró ni reingresó a ningún cliente.";
            logger.warn("Carga diaria subcartera {}: {}", subPortfolioId, advertencia);
            result.put("advertenciaCartera", advertencia);
            return Set.of();
        }

        List<String> columnas = new ArrayList<>();
        columnas.add(sanitizedLinkField);
        columnas.addAll(columnasArchivo);
        columnas.addAll(columnasDerivadas(headersInicial, data, columnas));
        Map<String, Object[]> archivo = new LinkedHashMap<>();
        for (Object[] fila : filasParaInicial(data, linkField, headersActualizacion, columnas, inicialHeaderMap)) {
            archivo.putIfAbsent(fila[0].toString(), fila);
        }
        HistorialCarteraService.MovimientoDiario movimiento = historialCarteraService.registrarDiaria(
                subPortfolioId, tableInicial, sanitizedLinkField, archivo.keySet());
        if (movimiento.advertencia() != null) {
            result.put("advertenciaCartera", movimiento.advertencia());
            return Set.of();
        }
        Set<String> reingresados = reingresar(subPortfolioId, tableInicial, headersInicial, columnas, archivo,
                movimiento.vuelven());
        int sinDatos = movimiento.vuelven().size() - reingresados.size();
        if (sinDatos > 0) {
            String advertencia = sinDatos + (sinDatos == 1
                    ? " cliente que vuelve no se reingresó" : " clientes que vuelven no se reingresaron")
                    + ": no se encontraron sus datos en la copia de la última carga inicial. "
                    + (sinDatos == 1 ? "Sigue inactivo." : "Siguen inactivos.");
            logger.warn("Carga diaria subcartera {}: {}", subPortfolioId, advertencia);
            result.put("advertenciaCartera", advertencia);
        }
        result.put("cartera", movimiento.resumen(reingresados.size()));
        return reingresados;
    }

    /**
     * Inserta en la tabla inicial a los clientes que vuelven. La diaria no trae teléfonos, dirección ni nombre
     * completo, y al sincronizar una fila sin teléfonos se borran los de la ficha: la fila se arma con la copia de la
     * última carga inicial, con las mismas reglas de esa carga, y encima van las columnas de la diaria. Al que no está
     * en la copia no se le inserta. Devuelve los códigos insertados.
     */
    private Set<String> reingresar(Integer subPortfolioId, String tableInicial, List<HeaderConfiguration> headersInicial,
                                   List<String> columnasDiaria, Map<String, Object[]> archivo, Set<String> vuelven) {
        if (vuelven.isEmpty()) {
            return Set.of();
        }
        String cabeceraCodigo = headersInicial.stream()
                .filter(h -> sanitizeColumnName(h.getHeaderName()).equalsIgnoreCase(columnasDiaria.get(0)))
                .map(h -> h.getSourceField() != null && !h.getSourceField().isBlank() ? h.getSourceField() : h.getHeaderName())
                .findFirst().orElse(columnasDiaria.get(0));
        Map<String, Map<String, Object>> copia = carteraCopiaService.filasDeUltimaInicial(subPortfolioId, cabeceraCodigo, vuelven);

        Set<String> columnasCopia = copia.values().stream().limit(1).flatMap(f -> f.keySet().stream())
                .map(this::normalizeHeaderName).collect(Collectors.toSet());
        Set<String> enDiaria = new HashSet<>();
        columnasDiaria.forEach(c -> enDiaria.add(c.toLowerCase()));
        List<HeaderConfiguration> soloInicial = headersInicial.stream()
                .filter(h -> enDiaria.add(sanitizeColumnName(h.getHeaderName()).toLowerCase()))
                .filter(h -> isOptionalBooleanHeader(h) || cabeceraEnArchivo(h, columnasCopia))
                .toList();
        List<String> columnas = new ArrayList<>(columnasDiaria);
        soloInicial.forEach(h -> columnas.add(sanitizeColumnName(h.getHeaderName())));

        List<Object[]> filas = new ArrayList<>();
        Set<String> codigos = new LinkedHashSet<>();
        for (String codigo : vuelven) {
            Map<String, Object> filaInicial = copia.get(codigo);
            Object[] filaDiaria = archivo.get(codigo);
            if (filaInicial == null || filaDiaria == null) {
                continue;
            }
            try {
                List<Object> valores = new ArrayList<>(Arrays.asList(filaDiaria));
                valores.addAll(prepareRowData(filaInicial, soloInicial, LoadType.INICIAL, 0).getValues());
                filas.add(valores.toArray());
                codigos.add(codigo);
            } catch (IllegalArgumentException e) {
                logger.warn("Subcartera {}: no se pudo recuperar a un cliente de la copia de la inicial: {}",
                        subPortfolioId, e.getMessage());
            }
        }
        historialCarteraService.insertarCjNuevos(tableInicial, columnas, filas, columnas.get(0));
        logger.info("Carga diaria subcartera {}: {} clientes reingresados con los datos de la última inicial",
                subPortfolioId, codigos.size());
        return codigos;
    }

    /** La cabecera viene en el archivo: por su columna de origen, su nombre o uno de sus alias. */
    private boolean cabeceraEnArchivo(HeaderConfiguration h, Set<String> columnasArchivo) {
        if (h.getSourceField() != null && !h.getSourceField().isBlank()) {
            return origenEnArchivo(columnasArchivo, h.getSourceField());
        }
        return columnasArchivo.contains(normalizeHeaderName(h.getHeaderName()))
                || h.getAliases() != null && h.getAliases().stream()
                        .anyMatch(a -> columnasArchivo.contains(normalizeHeaderName(a.getAlias())));
    }

    /** Fecha más reciente, por nombre de archivo, de las diarias cargadas con éxito en los últimos 45 días. */
    private LocalDate ultimaDiariaCargada(Integer subPortfolioId) {
        LocalDate hoy = LocalDate.now();
        return jdbcTemplate.queryForList("SELECT nombre_archivo FROM cashi_db.historial_importaciones WHERE id_subcartera = ? "
                                + "AND ruta_archivo = ? AND estado = 'SUCCESS' AND fecha_procesamiento >= ?",
                        String.class, subPortfolioId, DailyLoadHistoryService.RUTA_CARGA_DIARIA_MANUAL,
                        java.sql.Date.valueOf(hoy.minusDays(45))).stream()
                .map(DailyFileDateUtil::extractDate)
                .flatMap(Optional::stream)
                .filter(f -> !f.isAfter(hoy))
                .max(LocalDate::compareTo)
                .orElse(null);
    }

    /**
     * Estado inicial «Nunca gestionado» (NC con detalle SIN GESTION) para los clientes de la tabla que todavía no
     * tienen estado calculado. Sin él, un cliente que entra por una carga queda fuera de los filtros por tipo de
     * contacto de campañas y del bot hasta que alguien lo gestiona; su primera gestión lo reemplaza por el real
     * (sp_actualizar_estado_cliente). No toca a quien ya tiene estado: es único por documento e inquilino.
     * Un error aquí no detiene la carga.
     */
    private void darEstadoInicial(SubPortfolio subPortfolio, String tabla, Map<String, Object> result) {
        try {
            Integer tenantId = subPortfolio.getPortfolio().getTenant().getId();
            Integer carteraId = subPortfolio.getPortfolio().getId();
            int nuevos = jdbcTemplate.update(
                    "INSERT IGNORE INTO cashi_discador_db.estado_cliente_calculado ("
                            + " documento_cliente, id_tenant, id_inquilino, id_cartera, id_subcartera,"
                            + " ultimo_estado, ultimo_estado_fecha, ultimo_estado_detalle,"
                            + " mejor_estado_mes, mejor_estado_mes_fecha, mejor_estado_mes_detalle,"
                            + " mejor_estado_historico, mejor_estado_historico_fecha, mejor_estado_historico_detalle,"
                            + " fecha_calculo, mes_calculo, anio_calculo) "
                            + "SELECT DISTINCT d.documento, ?, ?, ?, ?,"
                            + " 'NC', NOW(), 'SIN GESTION', 'NC', NOW(), 'SIN GESTION', 'NC', NOW(), 'SIN GESTION',"
                            + " NOW(), MONTH(CURDATE()), YEAR(CURDATE()) "
                            + "FROM `" + tabla + "` d "
                            + "WHERE d.documento IS NOT NULL AND d.documento <> '' AND CHAR_LENGTH(d.documento) <= 50",
                    tenantId, tenantId, carteraId, subPortfolio.getId());
            logger.info("Estado inicial de clientes, subcartera {}: {} clientes nuevos como Nunca gestionado",
                    subPortfolio.getId(), nuevos);
            result.put("estadoInicialClientes", nuevos);
        } catch (Exception e) {
            logger.warn("Estado inicial de clientes, subcartera {}: no se pudo registrar: {}",
                    subPortfolio.getId(), e.getMessage());
            result.put("estadoInicialError", e.getMessage());
        }
    }

    /** Valor de una columna para una fila del archivo, con la regex de su cabecera. Null si no hay cabecera. */
    private String valorDeCabecera(Map<String, Object> row, List<HeaderConfiguration> headers, String columnName) {
        String value = extractIdentityValue(row, headers, columnName);
        if (value == null) {
            return null;
        }
        for (HeaderConfiguration header : headers) {
            if (sanitizeColumnName(header.getHeaderName()).equals(columnName)
                    && header.getRegexPattern() != null && !header.getRegexPattern().trim().isEmpty()) {
                return applyRegexTransformation(value, header.getRegexPattern(), header.getHeaderName());
            }
        }
        return value;
    }

    private record SpUpdateResult(int updated, int notFound, Set<String> matchedLinks) {}

    /**
     * Ejecuta una actualización masiva por link field vía staging + sp_importar_actualizar (set-based).
     * stagingRows: cada fila = [__row(Integer), __link(String), val_col1, val_col2, ...] alineado a dataColumns.
     * Devuelve {actualizados, no_encontrados, conjunto de __link que matchearon} — los matched sirven
     * para la sincronización selectiva de la carga diaria.
     *
     * NOTA: el conteo de no_encontrados usa un LEFT JOIN real (link ausente en destino), a diferencia
     * del legacy que contaba ROW_COUNT()==0 (incluía filas sin cambios). El SP es deliberadamente más
     * correcto; no se fuerza paridad con legacy.
     */
    private SpUpdateResult runImportUpdateViaSp(String tableName, String linkColumnName, boolean useCoalesce,
                                                List<String> dataColumns, List<Object[]> stagingRows) {
        if (stagingRows.isEmpty()) {
            return new SpUpdateResult(0, 0, new HashSet<>());
        }
        final String staging = "stg_" + tableName + "_"
                + UUID.randomUUID().toString().replace("-", "").substring(0, 8);
        try {
            String collation = jdbcTemplate.queryForObject(
                    "SELECT table_collation FROM information_schema.tables WHERE table_schema = DATABASE() AND table_name = ?",
                    String.class, tableName);
            if (collation == null) collation = "utf8mb4_unicode_ci";
            String charset = collation.contains("_") ? collation.substring(0, collation.indexOf('_')) : "utf8mb4";

            Map<String, String> destColTypes = new HashMap<>();
            jdbcTemplate.query(
                    "SELECT LOWER(column_name) cn, column_type ct FROM information_schema.columns WHERE table_schema = DATABASE() AND table_name = ?",
                    rs -> { destColTypes.put(rs.getString("cn"), rs.getString("ct")); }, tableName);

            // Staging TEMPORARY (no commit implícito -> flujo atómico). __link hereda la colación
            // del destino (vía COLLATE de la tabla) -> el JOIN no choca entre colaciones.
            StringBuilder ddl = new StringBuilder("CREATE TEMPORARY TABLE `").append(staging)
                    .append("` (__row INT NOT NULL, __link VARCHAR(255) NULL");
            StringBuilder insertCols = new StringBuilder("__row, __link");
            StringBuilder insertPh = new StringBuilder("?, ?");
            StringBuilder setClause = new StringBuilder();  // p_set armado en Java (COALESCE o no)
            boolean firstCol = true;
            for (String col : dataColumns) {
                String type = destColTypes.getOrDefault(col.toLowerCase(), "VARCHAR(255)");
                ddl.append(", `").append(col).append("` ").append(type);
                insertCols.append(", `").append(col).append("`");
                insertPh.append(", ?");
                if (!firstCol) setClause.append(", ");
                if (useCoalesce) {
                    setClause.append("d.`").append(col).append("`=COALESCE(s.`").append(col).append("`, d.`").append(col).append("`)");
                } else {
                    setClause.append("d.`").append(col).append("`=s.`").append(col).append("`");
                }
                firstCol = false;
            }
            ddl.append(", KEY idx_link (__link)) ENGINE=InnoDB DEFAULT CHARSET=")
                    .append(charset).append(" COLLATE=").append(collation);
            jdbcTemplate.execute(ddl.toString());

            jdbcTemplate.batchUpdate("INSERT INTO `" + staging + "` (" + insertCols + ") VALUES (" + insertPh + ")", stagingRows);

            final String pSet = setClause.toString();
            Map<String, Integer> spOut = jdbcTemplate.execute(connection -> {
                CallableStatement cs = connection.prepareCall("{CALL sp_importar_actualizar(?, ?, ?, ?, ?, ?)}");
                cs.setString(1, staging);
                cs.setString(2, tableName);
                cs.setString(3, linkColumnName);
                cs.setString(4, pSet);
                cs.registerOutParameter(5, Types.INTEGER);
                cs.registerOutParameter(6, Types.INTEGER);
                return cs;
            }, (CallableStatement cs) -> {
                cs.execute();
                Map<String, Integer> m = new HashMap<>();
                m.put("updated", cs.getInt(5));
                m.put("notFound", cs.getInt(6));
                return m;
            });

            // Links que matchearon (para sync selectivo de la carga diaria)
            Set<String> matched = new HashSet<>();
            jdbcTemplate.query("SELECT DISTINCT s.__link AS l FROM `" + staging + "` s JOIN `" + tableName
                            + "` d ON d.`" + linkColumnName + "` = s.__link WHERE s.__link IS NOT NULL",
                    rs -> { String l = rs.getString("l"); if (l != null) matched.add(l); });

            return new SpUpdateResult(spOut.get("updated"), spOut.get("notFound"), matched);
        } finally {
            try {
                jdbcTemplate.execute("DROP TEMPORARY TABLE IF EXISTS `" + staging + "`");
            } catch (Exception e) {
                logger.warn("No se pudo eliminar la tabla staging {}: {}", staging, e.getMessage());
            }
        }
    }

    /**
     * Variante SP de updateComplementaryDataInTable: staging + sp_importar_actualizar (sin COALESCE).
     * Java conserva la preparación (resolución de columnas, conversión de tipos). Activado por app.import.engine=sp.
     */
    private Map<String, Object> updateComplementaryDataInTableViaSp(Integer subPortfolioId, LoadType loadType,
                                                                    List<Map<String, Object>> data, String linkField) {
        long startTime = System.currentTimeMillis();
        SubPortfolio subPortfolio = subPortfolioRepository.findById(subPortfolioId)
                .orElseThrow(() -> new IllegalArgumentException("Subcartera no encontrada con ID: " + subPortfolioId));

        String tableName = buildTableName(subPortfolio, loadType);
        if (!dynamicTableExists(tableName)) {
            throw new IllegalArgumentException("La tabla dinámica no existe. Debe cargar primero el archivo principal con los datos iniciales.");
        }

        List<HeaderConfiguration> headers = headerConfigurationRepository.findBySubPortfolioAndLoadType(subPortfolio, loadType);
        if (headers.isEmpty()) {
            throw new IllegalArgumentException("No hay cabeceras configuradas para esta subcartera y tipo de carga.");
        }

        String linkColumnName = findLinkColumnName(linkField, headers);
        Set<String> existingColumns = loadTableColumns(tableName);

        Map<String, HeaderConfiguration> headerMap = new HashMap<>();
        for (HeaderConfiguration header : headers) {
            headerMap.put(normalizeHeaderName(header.getHeaderName()), header);
        }

        if (data.isEmpty()) {
            return buildComplementaryResult(0, 0, 0, 0, tableName, new ArrayList<>(), startTime);
        }

        Map<String, Object> sampleRow = data.get(0);
        List<ColumnUpdateInfo> columnsToUpdate = new ArrayList<>();
        for (String columnKey : sampleRow.keySet()) {
            if (normalizeHeaderName(columnKey).equals(normalizeHeaderName(linkField))) {
                continue;
            }
            String sanitizedColumn = sanitizeColumnName(columnKey);
            if (existingColumns.contains(sanitizedColumn.toLowerCase())) {
                HeaderConfiguration matchingHeader = headerMap.get(normalizeHeaderName(columnKey));
                columnsToUpdate.add(new ColumnUpdateInfo(columnKey, sanitizedColumn, matchingHeader));
            }
        }

        if (columnsToUpdate.isEmpty()) {
            return buildComplementaryResult(data.size(), 0, 0, data.size(), tableName,
                    List.of("No se encontraron columnas válidas para actualizar"), startTime);
        }

        List<String> dataColumns = new ArrayList<>();
        for (ColumnUpdateInfo c : columnsToUpdate) {
            dataColumns.add(c.sanitizedName());
        }

        List<String> errors = new ArrayList<>();
        List<Object[]> stagingRows = new ArrayList<>();
        for (int i = 0; i < data.size(); i++) {
            Map<String, Object> row = data.get(i);
            Object linkValue = getValueFromRowData(row, linkField);
            if (linkValue == null || linkValue.toString().trim().isEmpty()) {
                errors.add("Fila " + (i + 1) + ": Campo de enlace vacío");
                continue;
            }
            Object[] sArgs = new Object[columnsToUpdate.size() + 2];
            sArgs[0] = i + 1;
            sArgs[1] = linkValue.toString().trim();
            for (int j = 0; j < columnsToUpdate.size(); j++) {
                ColumnUpdateInfo col = columnsToUpdate.get(j);
                Object value = getValueFromRowData(row, col.originalName());
                sArgs[j + 2] = convertValueForUpdate(value, col.header());
            }
            stagingRows.add(sArgs);
        }

        SpUpdateResult sp = runImportUpdateViaSp(tableName, linkColumnName, false, dataColumns, stagingRows);
        logger.info("✅ [SP] Actualización complementaria: {} actualizados, {} no encontrados, {} con error",
                sp.updated(), sp.notFound(), errors.size());
        return buildComplementaryResult(data.size(), sp.updated(), sp.notFound(), errors.size(), tableName, errors, startTime);
    }

    /**
     * Busca una columna de identificación en las cabeceras configuradas
     */
    private String findIdentityColumn(List<HeaderConfiguration> headers, String... possibleNames) {
        for (String name : possibleNames) {
            String normalizedName = normalizeHeaderName(name);
            for (HeaderConfiguration header : headers) {
                if (normalizeHeaderName(header.getHeaderName()).equals(normalizedName)) {
                    return sanitizeColumnName(header.getHeaderName());
                }
                // También buscar en sourceField
                if (header.getSourceField() != null &&
                    normalizeHeaderName(header.getSourceField()).equals(normalizedName)) {
                    return sanitizeColumnName(header.getHeaderName());
                }
            }
        }
        return null;
    }

    /**
     * Carga identificadores existentes de la tabla en un mapa, usando paginación
     * para evitar problemas de memoria con tablas grandes
     */
    private Map<String, Integer> loadExistingIdentifiers(String tableName, String columnName) {
        Map<String, Integer> identifiers = new HashMap<>();

        // Validar nombres de tabla y columna
        String safeTableName = validateAndSanitizeTableName(tableName);
        String safeColumnName = sanitizeColumnName(columnName);

        try {
            // Primero contar el total de registros
            String countSql = "SELECT COUNT(*) FROM " + safeTableName +
                             " WHERE " + safeColumnName + " IS NOT NULL AND " + safeColumnName + " != ''";
            Integer totalCount = jdbcTemplate.queryForObject(countSql, Integer.class);

            if (totalCount == null || totalCount == 0) {
                logger.debug("No hay identificadores existentes en {}.{}", safeTableName, safeColumnName);
                return identifiers;
            }

            logger.info("Cargando {} identificadores de {}.{} en batches de {}",
                       totalCount, safeTableName, safeColumnName, BATCH_SIZE_FOR_IDENTIFIER_LOAD);

            // Cargar en batches para evitar problemas de memoria
            int offset = 0;
            while (offset < totalCount) {
                String sql = "SELECT id, " + safeColumnName + " FROM " + safeTableName +
                            " WHERE " + safeColumnName + " IS NOT NULL AND " + safeColumnName + " != ''" +
                            " LIMIT " + BATCH_SIZE_FOR_IDENTIFIER_LOAD + " OFFSET " + offset;

                jdbcTemplate.query(sql, rs -> {
                    String value = rs.getString(safeColumnName);
                    if (value != null && !value.trim().isEmpty()) {
                        identifiers.put(value.toLowerCase().trim(), rs.getInt("id"));
                    }
                });

                offset += BATCH_SIZE_FOR_IDENTIFIER_LOAD;

                if (offset < totalCount) {
                    logger.debug("Progreso: {}/{} identificadores cargados", Math.min(offset, totalCount), totalCount);
                }
            }

            logger.info("Total de {} identificadores cargados de {}.{}", identifiers.size(), safeTableName, safeColumnName);

        } catch (Exception e) {
            logger.error("Error cargando identificadores de {}.{}: {}", safeTableName, safeColumnName, e.getMessage(), e);
        }
        return identifiers;
    }

    /**
     * Extrae el valor de identificación de una fila
     */
    private String extractIdentityValue(Map<String, Object> row, List<HeaderConfiguration> headers, String columnName) {
        if (columnName == null) return null;

        // Buscar la cabecera correspondiente
        for (HeaderConfiguration header : headers) {
            if (sanitizeColumnName(header.getHeaderName()).equals(columnName)) {
                Object value;
                if (header.getSourceField() != null && !header.getSourceField().trim().isEmpty()) {
                    value = valorDeOrigen(row, header.getSourceField());
                } else {
                    value = getValueFromRowDataWithAliases(row, header);
                }
                return value != null ? value.toString() : null;
            }
        }
        return null;
    }

    /**
     * Clase para almacenar datos preparados con ID para UPSERT
     */
    private static class PreparedRowDataWithId extends PreparedRowData {
        private final Integer existingId;
        private final String identityValue;
        private final String nameValue;

        public PreparedRowDataWithId(int rowNumber, List<Object> values, Integer existingId,
                                     String identityValue, String nameValue) {
            super(rowNumber, values);
            this.existingId = existingId;
            this.identityValue = identityValue;
            this.nameValue = nameValue;
        }

        public Integer getExistingId() { return existingId; }
        public String getIdentityValue() { return identityValue; }
        public String getNameValue() { return nameValue; }
    }

    /**
     * Clase interna para almacenar datos de fila preparada
     */
    private static class PreparedRowData {
        protected final int rowNumber;
        protected final List<Object> values;

        public PreparedRowData(int rowNumber, List<Object> values) {
            this.rowNumber = rowNumber;
            this.values = values;
        }

        public int getRowNumber() {
            return rowNumber;
        }

        public List<Object> getValues() {
            return values;
        }
    }

    /**
     * Prepara una fila validando y convirtiendo los valores según las configuraciones de cabeceras
     * No inserta en BD, solo valida y prepara los datos
     */
    private PreparedRowData prepareRowData(Map<String, Object> rowData, List<HeaderConfiguration> headers,
                                           LoadType loadType, int rowNumber) {
        List<Object> values = new ArrayList<>();

        for (HeaderConfiguration header : headers) {
            // Obtener el valor: puede venir directo o por transformación
            Object value;
            if (header.getSourceField() != null && !header.getSourceField().trim().isEmpty()) {
                // Este campo se deriva de otro mediante transformación (case-insensitive)
                Object sourceValue = valorDeOrigen(rowData, header.getSourceField());
                if (sourceValue != null) {
                    String sourceStr = sourceValue.toString();

                    // Aplicar regex si está configurado
                    if (header.getRegexPattern() != null && !header.getRegexPattern().trim().isEmpty()) {
                        value = applyRegexTransformation(sourceStr, header.getRegexPattern(), header.getHeaderName());
                    } else {
                        // Sin regex, copiar el valor tal cual
                        value = sourceStr;
                    }
                } else {
                    value = null;
                }
            } else {
                // Campo normal: obtener directamente del CSV usando alias si es necesario
                value = getValueFromRowDataWithAliases(rowData, header);
            }

            boolean isEmpty = value == null ||
                             (value instanceof String && ((String) value).trim().isEmpty());

            // Los booleanos opcionales de la carga inicial se almacenan como false (BIT 0),
            // incluso cuando la columna no viene en el archivo del proveedor.
            if (isEmpty && loadType == LoadType.INICIAL && isOptionalBooleanHeader(header)) {
                value = false;
                isEmpty = false;
            }

            // ========== VALIDACIÓN DE CAMPOS OBLIGATORIOS ==========
            // Validar que campos obligatorios tengan valor
            if (header.getRequired() != null && header.getRequired() == 1) {
                if (isEmpty) {
                    throw new IllegalArgumentException(
                        "El campo obligatorio '" + header.getHeaderName() + "' no puede estar vacío"
                    );
                }
            }

            // Si el campo NO es obligatorio y está vacío, convertir a NULL
            if (isEmpty) {
                value = null;
            }

            // Usar DataTypeValidator para validar y convertir el valor
            DataTypeValidator.ValidationResult validationResult = DataTypeValidator.validate(
                value,
                header.getDataType(),
                header.getFormat(),
                header.getHeaderName(),
                header.getRequired() != null && header.getRequired() == 1
            );

            if (!validationResult.isValid()) {
                throw new IllegalArgumentException(validationResult.getErrorMessage());
            }

            values.add(validationResult.getConvertedValue());
        }

        return new PreparedRowData(rowNumber, values);
    }

    private boolean isOptionalBooleanHeader(HeaderConfiguration header) {
        if (header == null || header.getRequired() != null && header.getRequired() == 1) {
            return false;
        }
        return "BOOLEANO".equalsIgnoreCase(header.getDataType())
                || "BOOLEAN".equalsIgnoreCase(header.getDataType());
    }

    // ==================== MÉTODOS BATCH ELIMINADOS ====================
    // Los siguientes métodos fueron eliminados como parte de la optimización sin batches:
    // - batchInsertRows, batchUpdateRows (2 overloads), batchInsertNewRows
    // - queryExistingIdentityCodes, insertRowToTable, createCustomerIfNeeded
    //
    // Las operaciones INSERT/UPDATE ahora se realizan fila por fila en:
    // - importDataToTable() - con jdbcTemplate.update()
    // - importDailyData() - con jdbcTemplate.update()
    // La sincronización de clientes ahora usa CustomerSyncService
    // ==================== FIN SECCIÓN BATCH ====================

    /**
     * Obtiene un valor del rowData de forma case-insensitive y flexible con espacios/guiones
     */
    private Object getValueFromRowData(Map<String, Object> rowData, String headerName) {
        if (headerName == null) return null;

        // Primero intentar búsqueda exacta
        if (rowData.containsKey(headerName)) {
            return rowData.get(headerName);
        }

        // Normalizar el nombre buscado para comparación flexible
        String normalizedSearch = normalizeHeaderName(headerName);

        // Buscar en todas las keys del mapa
        for (Map.Entry<String, Object> entry : rowData.entrySet()) {
            String key = entry.getKey();
            if (key != null && normalizeHeaderName(key).equals(normalizedSearch)) {
                logger.debug("Mapeo flexible: '{}' encontrado como '{}' en CSV", headerName, key);
                return entry.getValue();
            }
        }

        // No encontrado
        logger.warn("Cabecera '{}' no encontrada en el CSV. Keys disponibles: {}",
                   headerName, rowData.keySet());
        return null;
    }

    /**
     * Obtiene un valor del rowData usando el nombre principal y todos los alias de la cabecera
     * Esto permite que el archivo Excel use cualquiera de los nombres configurados como alias
     */
    private Object getValueFromRowDataWithAliases(Map<String, Object> rowData, HeaderConfiguration header) {
        if (header == null) return null;

        // 1. Primero buscar por nombre principal
        Object value = getValueFromRowData(rowData, header.getHeaderName());
        if (value != null) {
            return value;
        }

        // 2. Si no encontró, buscar por cada alias
        if (header.getAliases() != null && !header.getAliases().isEmpty()) {
            for (var alias : header.getAliases()) {
                if (alias.getAlias() != null && !alias.getAlias().equalsIgnoreCase(header.getHeaderName())) {
                    value = getValueFromRowData(rowData, alias.getAlias());
                    if (value != null) {
                        logger.debug("Valor encontrado por alias: '{}' -> '{}' para cabecera '{}'",
                                    alias.getAlias(), value, header.getHeaderName());
                        return value;
                    }
                }
            }
        }

        // 3. No encontrado por ningún nombre
        return null;
    }

    /**
     * Parsea una fecha de forma flexible, intentando múltiples formatos comunes.
     * Delegado a DateParserUtil para centralizar la lógica de parseo de fechas.
     *
     * @param dateStr String con la fecha a parsear
     * @param configuredFormat Formato configurado en la cabecera (puede ser null)
     * @return LocalDate parseado
     * @throws IllegalArgumentException si no se puede parsear con ningún formato
     */
    private LocalDate parseFlexibleDate(String dateStr, String configuredFormat) {
        return DateParserUtil.parseFlexibleDate(dateStr, configuredFormat);
    }

    /**
     * Normaliza un nombre de cabecera para comparación flexible:
     * - A minúsculas
     * - Espacios y guiones bajos se tratan igual
     * - Sin acentos
     * - Sin caracteres especiales excepto letras, números y _
     */
    private String normalizeHeaderName(String headerName) {
        if (headerName == null) return "";

        return headerName
                .toLowerCase()
                .trim()
                // Normalizar acentos
                .replaceAll("[áàäâ]", "a")
                .replaceAll("[éèëê]", "e")
                .replaceAll("[íìïî]", "i")
                .replaceAll("[óòöô]", "o")
                .replaceAll("[úùüû]", "u")
                .replaceAll("[ñ]", "n")
                // Reemplazar espacios por guión bajo para normalizar
                .replaceAll("\\s+", "_")
                // Eliminar caracteres especiales excepto letras, números y guión bajo
                .replaceAll("[^a-z0-9_]", "")
                // Eliminar guiones bajos duplicados
                .replaceAll("_+", "_")
                // Eliminar guiones bajos al inicio o final
                .replaceAll("^_|_$", "");
    }
    
    /**
     * Aplica una transformación regex a un valor
     */
    private String applyRegexTransformation(String sourceValue, String regexPattern, String fieldName) {
        try {
            java.util.regex.Pattern pattern = java.util.regex.Pattern.compile(regexPattern);
            java.util.regex.Matcher matcher = pattern.matcher(sourceValue);

            if (matcher.find()) {
                // Si el regex tiene grupos de captura, extraer el primero
                if (matcher.groupCount() > 0) {
                    return matcher.group(1);
                } else {
                    // Si no tiene grupos, retornar el match completo
                    return matcher.group(0);
                }
            } else {
                logger.warn("⚠️ Regex no coincidió para campo {}: patrón='{}' valor='{}'",
                           fieldName, regexPattern, sourceValue);
                return null;
            }
        } catch (Exception e) {
            logger.error("❌ Error aplicando regex para campo {}: {}", fieldName, e.getMessage());
            throw new IllegalArgumentException("Error en transformación regex para campo " + fieldName + ": " + e.getMessage());
        }
    }

    /**
     * Crea métodos de contacto (teléfonos y emails) para un cliente
     */
    private void createContactMethodsForCustomer(Customer customer, Map<String, String> transformedData, List<HeaderConfiguration> headers) {
        try {
            // Definir los campos de contacto y sus tipos
            Map<String, String> contactFields = Map.of(
                "telefono_principal", "telefono",
                "telefono_secundario", "telefono",
                "telefono_trabajo", "telefono",
                "telefono_referencia_1", "telefono",
                "telefono_referencia_2", "telefono",
                "email", "email"
            );
            

            LocalDate today = LocalDate.now();
            int contactMethodsCreated = 0;

            // Iterar sobre cada campo de contacto
            for (Map.Entry<String, String> entry : contactFields.entrySet()) {
                String fieldCode = entry.getKey();
                String contactType = entry.getValue();

                // Obtener el valor del campo desde transformedData
                String value = transformedData.get(fieldCode);

                if (value != null && !value.trim().isEmpty()) {
                    // Buscar la etiqueta (headerName) correspondiente
                    String label = headers.stream()
                            .filter(h -> h.getFieldDefinition() != null &&
                                       fieldCode.equals(h.getFieldDefinition().getFieldCode()))
                            .map(HeaderConfiguration::getHeaderName)
                            .findFirst()
                            .orElse(fieldCode); // Si no se encuentra, usar el fieldCode

                    // Crear el método de contacto
                    ContactMethod contactMethod = ContactMethod.builder()
                            .customer(customer)
                            .contactType(contactType)
                            .subtype(fieldCode)
                            .value(value)
                            .label(label)
                            .importDate(today)
                            .status("ACTIVO")
                            .build();

                    contactMethodRepository.save(contactMethod);
                    contactMethodsCreated++;

                    logger.debug("✅ Método de contacto creado: tipo={}, subtipo={}, valor={}",
                               contactType, fieldCode, value);
                }
            }

            if (contactMethodsCreated > 0) {
                logger.info("✅ Se crearon {} métodos de contacto para el cliente ID={}",
                           contactMethodsCreated, customer.getId());
            }

        } catch (Exception e) {
            logger.error("Error al crear métodos de contacto para cliente ID={}: {}",
                        customer.getId(), e.getMessage());
        }
    }

    // ==================== ACTUALIZACIÓN DE DATOS COMPLEMENTARIOS ====================

    @Override
    @Transactional
    public Map<String, Object> updateComplementaryDataInTable(Integer subPortfolioId, LoadType loadType,
                                                               List<Map<String, Object>> data, String linkField) {
        if ("sp".equalsIgnoreCase(importEngine)) {
            return updateComplementaryDataInTableViaSp(subPortfolioId, loadType, data, linkField);
        }
        long startTime = System.currentTimeMillis();
        logger.info("📦 Actualizando datos complementarios: subPortfolioId={}, loadType={}, linkField={}, rows={}",
                   subPortfolioId, loadType, linkField, data.size());

        // Validar que la subcartera existe
        SubPortfolio subPortfolio = subPortfolioRepository.findById(subPortfolioId)
                .orElseThrow(() -> new IllegalArgumentException("Subcartera no encontrada con ID: " + subPortfolioId));

        String tableName = buildTableName(subPortfolio, loadType);

        // Verificar que la tabla existe
        if (!dynamicTableExists(tableName)) {
            throw new IllegalArgumentException("La tabla dinámica no existe. Debe cargar primero el archivo principal con los datos iniciales.");
        }

        // Obtener las configuraciones de cabeceras
        List<HeaderConfiguration> headers = headerConfigurationRepository.findBySubPortfolioAndLoadType(subPortfolio, loadType);
        if (headers.isEmpty()) {
            throw new IllegalArgumentException("No hay cabeceras configuradas para esta subcartera y tipo de carga.");
        }

        // Buscar la columna de enlace
        String linkColumnName = findLinkColumnName(linkField, headers);
        logger.info("✅ Campo de enlace '{}' mapeado a columna '{}'", linkField, linkColumnName);

        // NOTA: El índice debe existir en la columna de identificación (documento/identity_code)
        // Se crea automáticamente al crear la tabla. Si el linkField es diferente,
        // considerar crear el índice manualmente en la BD para optimizar rendimiento.

        // ========== OPTIMIZACIÓN 2: Cargar columnas existentes UNA SOLA VEZ ==========
        Set<String> existingColumns = loadTableColumns(tableName);
        logger.info("📊 Columnas existentes en tabla: {}", existingColumns.size());

        // ========== OPTIMIZACIÓN 3: Pre-computar mapeo de cabeceras ==========
        Map<String, HeaderConfiguration> headerMap = new HashMap<>();
        for (HeaderConfiguration header : headers) {
            String normalizedName = normalizeHeaderName(header.getHeaderName());
            headerMap.put(normalizedName, header);
        }

        if (data.isEmpty()) {
            return buildComplementaryResult(0, 0, 0, 0, tableName, new ArrayList<>(), startTime);
        }

        // ========== OPTIMIZACIÓN 4: Identificar columnas a actualizar (solo una vez) ==========
        Map<String, Object> sampleRow = data.get(0);
        List<ColumnUpdateInfo> columnsToUpdate = new ArrayList<>();

        for (String columnKey : sampleRow.keySet()) {
            // Saltar el campo de enlace
            if (normalizeHeaderName(columnKey).equals(normalizeHeaderName(linkField))) {
                continue;
            }

            String sanitizedColumn = sanitizeColumnName(columnKey);

            // Verificar si la columna existe (usando el cache)
            if (existingColumns.contains(sanitizedColumn.toLowerCase())) {
                HeaderConfiguration matchingHeader = headerMap.get(normalizeHeaderName(columnKey));
                columnsToUpdate.add(new ColumnUpdateInfo(columnKey, sanitizedColumn, matchingHeader));
            } else {
                logger.debug("Columna '{}' no existe en tabla, ignorando", sanitizedColumn);
            }
        }

        if (columnsToUpdate.isEmpty()) {
            logger.warn("No hay columnas válidas para actualizar");
            return buildComplementaryResult(data.size(), 0, 0, data.size(), tableName,
                List.of("No se encontraron columnas válidas para actualizar"), startTime);
        }

        logger.info("📝 Columnas a actualizar: {}", columnsToUpdate.stream()
            .map(c -> c.sanitizedName).toList());

        // ========== OPTIMIZACIÓN 5: Construir SQL una sola vez ==========
        String updateSql = buildComplementaryUpdateSql(tableName, columnsToUpdate, linkColumnName);
        logger.debug("SQL de actualización: {}", updateSql);

        // ========== PROCESAR TODAS LAS FILAS ==========
        int updatedRows = 0;
        int notFoundRows = 0;
        List<String> errors = new ArrayList<>();

        int logInterval = Math.max(1, data.size() / 10); // Log cada 10%

        for (int i = 0; i < data.size(); i++) {
            Map<String, Object> row = data.get(i);

            try {
                // Obtener valor del campo de enlace
                Object linkValue = getValueFromRowData(row, linkField);
                if (linkValue == null || linkValue.toString().trim().isEmpty()) {
                    errors.add("Fila " + (i + 1) + ": Campo de enlace vacío");
                    continue;
                }

                // Preparar valores para el UPDATE
                Object[] args = new Object[columnsToUpdate.size() + 1];
                int idx = 0;

                for (ColumnUpdateInfo col : columnsToUpdate) {
                    Object value = getValueFromRowData(row, col.originalName);
                    args[idx++] = convertValueForUpdate(value, col.header);
                }

                // Último parámetro: valor del campo de enlace para WHERE
                args[idx] = linkValue.toString().trim();

                // Ejecutar UPDATE
                int rowsAffected = jdbcTemplate.update(updateSql, args);

                if (rowsAffected > 0) {
                    updatedRows += rowsAffected;
                } else {
                    notFoundRows++;
                }

            } catch (Exception e) {
                errors.add("Fila " + (i + 1) + ": " + e.getMessage());
                logger.debug("Error en fila {}: {}", i + 1, e.getMessage());
            }

            // Log de progreso
            if ((i + 1) % logInterval == 0 || i == data.size() - 1) {
                logger.info("📊 Progreso: {}/{} registros procesados ({}%)",
                           i + 1, data.size(), ((i + 1) * 100 / data.size()));
            }
        }

        long duration = System.currentTimeMillis() - startTime;
        logger.info("✅ Actualización complementaria completada en {}ms: {} actualizados, {} no encontrados, {} errores",
                   duration, updatedRows, notFoundRows, errors.size());

        return buildComplementaryResult(data.size(), updatedRows, notFoundRows, errors.size(), tableName, errors, startTime);
    }

    /**
     * Carga todas las columnas existentes en una tabla (optimización para evitar consultas repetidas)
     */
    private Set<String> loadTableColumns(String tableName) {
        String safeTableName = validateAndSanitizeTableName(tableName);
        String sql = "SELECT column_name FROM information_schema.columns " +
                    "WHERE table_schema = DATABASE() AND table_name = ?";
        List<String> columns = jdbcTemplate.queryForList(sql, String.class, safeTableName);
        return columns.stream()
            .map(String::toLowerCase)
            .collect(java.util.stream.Collectors.toSet());
    }

    /**
     * Encuentra el nombre de columna de enlace en las cabeceras
     */
    private String findLinkColumnName(String linkField, List<HeaderConfiguration> headers) {
        String normalizedLinkField = normalizeHeaderName(linkField);

        for (HeaderConfiguration header : headers) {
            if (normalizeHeaderName(header.getHeaderName()).equals(normalizedLinkField)) {
                return sanitizeColumnName(header.getHeaderName());
            }
            if (header.getSourceField() != null && normalizeHeaderName(header.getSourceField()).equals(normalizedLinkField)) {
                return sanitizeColumnName(header.getHeaderName());
            }
        }

        // Si no se encontró, usar nombre sanitizado directamente
        logger.warn("⚠️ Campo de enlace '{}' no encontrado en cabeceras, usando nombre directo", linkField);
        return sanitizeColumnName(linkField);
    }

    /**
     * Información de una columna a actualizar
     */
    private record ColumnUpdateInfo(String originalName, String sanitizedName, HeaderConfiguration header) {}

    /**
     * Construye el SQL de UPDATE para carga complementaria
     */
    private String buildComplementaryUpdateSql(String tableName, List<ColumnUpdateInfo> columns, String linkColumnName) {
        StringBuilder sql = new StringBuilder("UPDATE ");
        sql.append(tableName);
        sql.append(" SET ");

        boolean first = true;
        for (ColumnUpdateInfo col : columns) {
            if (!first) {
                sql.append(", ");
            }
            sql.append(col.sanitizedName).append(" = ?");
            first = false;
        }

        sql.append(" WHERE ").append(linkColumnName).append(" = ?");
        return sql.toString();
    }

    /**
     * Construye el resultado de la operación complementaria
     */
    private Map<String, Object> buildComplementaryResult(int totalRows, int updatedRows, int notFoundRows,
                                                          int failedRows, String tableName, List<String> errors,
                                                          long startTime) {
        Map<String, Object> result = new HashMap<>();
        result.put("totalRows", totalRows);
        result.put("updatedRows", updatedRows);
        result.put("notFoundRows", notFoundRows);
        result.put("failedRows", failedRows);
        result.put("tableName", tableName);
        result.put("durationMs", System.currentTimeMillis() - startTime);

        if (!errors.isEmpty()) {
            result.put("errors", errors.size() > 10 ? errors.subList(0, 10) : errors);
            result.put("totalErrors", errors.size());
        }

        return result;
    }

    /**
     * Verifica si una columna existe en la tabla
     */
    private boolean columnExists(String tableName, String columnName) {
        try {
            String safeTableName = validateAndSanitizeTableName(tableName);
            String safeColumnName = sanitizeColumnName(columnName);

            String sql = "SELECT COUNT(*) FROM information_schema.columns " +
                        "WHERE table_schema = DATABASE() AND table_name = ? AND column_name = ?";
            Integer count = jdbcTemplate.queryForObject(sql, Integer.class, safeTableName, safeColumnName);
            return count != null && count > 0;
        } catch (Exception e) {
            logger.error("Error al verificar existencia de columna {}.{}: {}", tableName, columnName, e.getMessage(), e);
            return false;
        }
    }

    /**
     * Convierte un valor según la configuración de cabecera (para UPDATE)
     * Usa DataTypeValidator para validación consistente
     */
    private Object convertValueForUpdate(Object value, HeaderConfiguration header) {
        if (value == null) return null;

        // Si no hay header, devolver el valor como string
        if (header == null) {
            return value.toString();
        }

        String dataType = header.getDataType();
        if (dataType == null) {
            return value.toString();
        }

        // Usar DataTypeValidator para validar y convertir (required=false para updates)
        DataTypeValidator.ValidationResult result = DataTypeValidator.validate(
            value,
            dataType,
            header.getFormat(),
            header.getHeaderName(),
            false  // No requerir para updates parciales
        );

        if (!result.isValid()) {
            logger.warn("Error validando valor para campo '{}': {}", header.getHeaderName(), result.getErrorMessage());
            return null;
        }

        return result.getConvertedValue();
    }

    /**
     * Detecta automáticamente el linkField basándose en las cabeceras configuradas
     * Busca campos como identity_code, cod_cli, codigo_identificacion
     */
    private String detectLinkField(List<HeaderConfiguration> headers) {
        // Lista de nombres de campo comunes para identificación de clientes
        List<String> identityFieldNames = List.of(
            "identity_code", "codigo_identificacion", "cod_cli", "customer_id",
            "id_cliente", "documento", "dni", "ruc", "num_documento"
        );

        for (String fieldName : identityFieldNames) {
            String columnName = findIdentityColumn(headers, fieldName);
            if (columnName != null) {
                logger.info("LinkField detectado automáticamente: {}", columnName);
                return columnName;
            }
        }

        // Si no se encuentra, usar el primer campo como fallback
        if (!headers.isEmpty()) {
            String fallback = sanitizeColumnName(headers.get(0).getHeaderName());
            logger.warn("No se detectó campo de identificación, usando fallback: {}", fallback);
            return fallback;
        }

        return null;
    }

    // ==================== CARGA DIARIA ====================

    /**
     * Importa datos de carga diaria.
     * Esta operación:
     * 1. Inserta/Actualiza datos en la tabla ACTUALIZACION (histórico diario)
     * 2. Actualiza los registros correspondientes en la tabla INICIAL (tabla maestra) usando el linkField
     * 3. Sincroniza los clientes SOLO desde la tabla INICIAL
     *
     * @param subPortfolioId ID de la subcartera
     * @param data Lista de registros a importar
     * @param linkField Campo de enlace para vincular registros con la tabla inicial
     * @param fileName Nombre del Excel; su fecha nombra la tabla histórica de esta carga
     * @return Mapa con estadísticas de la operación
     */
    @Override
    @Transactional
    public Map<String, Object> importDailyData(Integer subPortfolioId, List<Map<String, Object>> data, String linkField,
                                               String fileName) {
        logger.info("📅 Iniciando carga diaria para SubPortfolio ID: {}, registros: {}, linkField: {}", subPortfolioId, data.size(), linkField);

        // Validar linkField
        if (linkField == null || linkField.trim().isEmpty()) {
            throw new IllegalArgumentException("El campo de enlace (linkField) es requerido para la carga diaria.");
        }

        // Validar la fecha del nombre del archivo (el front ya la valida antes del snapshot)
        LocalDate fechaArchivo = DailyFileDateUtil.extractDate(fileName)
                .orElseThrow(() -> new IllegalArgumentException(DailyFileDateUtil.MENSAJE_FECHA_INVALIDA));

        // Validar que la subcartera existe
        SubPortfolio subPortfolio = subPortfolioRepository.findById(subPortfolioId)
                .orElseThrow(() -> new IllegalArgumentException("Subcartera no encontrada con ID: " + subPortfolioId));

        String tableActualizacion = buildTableName(subPortfolio, LoadType.ACTUALIZACION);
        String tableInicial = buildTableName(subPortfolio, LoadType.INICIAL);

        // Verificar que ambas tablas existen
        if (!dynamicTableExists(tableActualizacion)) {
            throw new IllegalArgumentException("La tabla de actualización no existe: " + tableActualizacion + ". Debe configurar las cabeceras de actualización primero.");
        }
        if (!dynamicTableExists(tableInicial)) {
            throw new IllegalArgumentException("La tabla inicial no existe: " + tableInicial + ". Debe realizar primero una carga inicial de mes.");
        }

        Map<String, Object> result = new HashMap<>();
        List<String> errors = new ArrayList<>();

        // ========== FASE 1: Importar a tabla ACTUALIZACION ==========
        logger.info("📊 Fase 1: Importando a tabla ACTUALIZACION ({})", tableActualizacion);
        Map<String, Object> actualizacionResult;
        try {
            actualizacionResult = importDataToTable(subPortfolioId, LoadType.ACTUALIZACION, data);
            result.put("actualizacion", actualizacionResult);
            logger.info("✅ Fase 1 completada: {} insertados, {} actualizados en tabla ACTUALIZACION",
                    actualizacionResult.get("insertedRows"), actualizacionResult.get("updatedRows"));
        } catch (Exception e) {
            logger.error("❌ Error en Fase 1 (ACTUALIZACION): {}", e.getMessage(), e);
            errors.add("Error importando a tabla de actualización: " + e.getMessage());
            result.put("actualizacionError", e.getMessage());
            actualizacionResult = Map.of("insertedRows", 0, "updatedRows", 0);
        }

        // ========== FASE 2: Actualizar tabla INICIAL ==========
        logger.info("📊 Fase 2: Actualizando tabla INICIAL ({})", tableInicial);

        // Obtener cabeceras de INICIAL para el mapeo
        List<HeaderConfiguration> headersInicial = headerConfigurationRepository.findBySubPortfolioAndLoadType(subPortfolio, LoadType.INICIAL);
        if (headersInicial.isEmpty()) {
            throw new IllegalArgumentException("No hay cabeceras configuradas para carga inicial.");
        }

        // Usar el campo de enlace proporcionado por el usuario
        // Sanitizar el nombre del campo para que coincida con el formato de las columnas en la tabla
        String sanitizedLinkField = sanitizeColumnName(linkField);
        logger.info("🔗 Campo de enlace proporcionado: {} (sanitizado: {})", linkField, sanitizedLinkField);

        // Actualizar registros en tabla INICIAL usando el campo de enlace
        int updatedInInicial = 0;
        int notFoundInInicial = 0;
        int failedInInicial = 0;

        // Obtener cabeceras de ACTUALIZACION para mapear los datos de entrada
        List<HeaderConfiguration> headersActualizacion = headerConfigurationRepository.findBySubPortfolioAndLoadType(subPortfolio, LoadType.ACTUALIZACION);

        // Crear mapa de nombre de columna sanitizado a HeaderConfiguration para INICIAL
        Map<String, HeaderConfiguration> inicialHeaderMap = new HashMap<>();
        for (HeaderConfiguration h : headersInicial) {
            inicialHeaderMap.put(sanitizeColumnName(h.getHeaderName()).toLowerCase(), h);
            // También mapear por sourceField si existe
            if (h.getSourceField() != null && !h.getSourceField().trim().isEmpty()) {
                inicialHeaderMap.put(h.getSourceField().toLowerCase().trim(), h);
            }
        }

        // La fecha del nombre del archivo debería ser la FECHA_PROCESO de sus datos: si no, solo se avisa
        String advertenciaFechaProceso = checkFechaProcesoMatchesFileDate(data, fechaArchivo, inicialHeaderMap);
        if (advertenciaFechaProceso != null) {
            logger.warn("Carga diaria subcartera {} ({}): {}", subPortfolioId, fileName, advertenciaFechaProceso);
            result.put("advertenciaFechaProceso", advertenciaFechaProceso);
        }

        // ========== FASE 1.5: Fecha de contención (antes de que la Fase 2 pise la contención) ==========
        result.put("fechaContencion", applyFechaContencionRule(
                tableInicial,
                headersInicial,
                inicialHeaderMap,
                sanitizedLinkField,
                linkField,
                headersActualizacion,
                data));

        // ========== BATCH UPDATE OPTIMIZADO ==========
        // Paso 1: Determinar todas las columnas que se pueden actualizar en INICIAL
        Set<String> columnsToUpdateSet = new LinkedHashSet<>();
        for (Map<String, Object> row : data) {
            for (String key : row.keySet()) {
                String columnKey = key.toLowerCase().trim();
                HeaderConfiguration inicialHeader = inicialHeaderMap.get(columnKey);
                if (inicialHeader == null) {
                    inicialHeader = inicialHeaderMap.get(sanitizeColumnName(columnKey).toLowerCase());
                }
                if (inicialHeader != null) {
                    String columnName = sanitizeColumnName(inicialHeader.getHeaderName());
                    if (!columnName.equalsIgnoreCase(sanitizedLinkField)) {
                        columnsToUpdateSet.add(columnName);
                    }
                }
            }
        }

        if (columnsToUpdateSet.isEmpty()) {
            logger.warn("⚠️ No hay columnas comunes entre los datos y la tabla INICIAL");
            result.put("inicial", Map.of("updatedRows", 0, "notFoundRows", data.size(), "failedRows", 0));
        } else {
            List<String> columnsList = new ArrayList<>(columnsToUpdateSet);

            // Sin COALESCE: el campo que llega vacío pisa la maestra, para que la ficha quede igual al archivo del
            // día y no muestre valores que el cliente ya no envía. Solo se actualizan las columnas que trae el archivo.
            if ("sp".equalsIgnoreCase(importEngine)) {
                // ===== Motor SP: staging + sp_importar_actualizar =====
                List<Object[]> stagingRows = new ArrayList<>();
                for (int i = 0; i < data.size(); i++) {
                    Map<String, Object> row = data.get(i);
                    String linkValue = extractLinkValue(row, linkField, headersActualizacion);
                    if (linkValue == null || linkValue.trim().isEmpty()) {
                        failedInInicial++;
                        errors.add("Fila " + (i + 1) + ": Campo de enlace vacío");
                        continue;
                    }
                    Object[] sArgs = new Object[columnsList.size() + 2];
                    sArgs[0] = i + 1;
                    sArgs[1] = linkValue.trim();
                    for (int j = 0; j < columnsList.size(); j++) {
                        sArgs[j + 2] = valorParaInicial(row, columnsList.get(j), inicialHeaderMap);
                    }
                    stagingRows.add(sArgs);
                }

                SpUpdateResult sp = runImportUpdateViaSp(tableInicial, sanitizedLinkField, false, columnsList, stagingRows);
                updatedInInicial = sp.updated();
                notFoundInInicial = sp.notFound();
                Set<String> updatedIdentificationCodes = sp.matchedLinks();

                logger.info("📊 [SP] Códigos de identificación actualizados: {}", updatedIdentificationCodes.size());
                result.put("updatedIdentificationCodes", updatedIdentificationCodes);
                result.put("inicial", Map.of(
                        "updatedRows", updatedInInicial,
                        "notFoundRows", notFoundInInicial,
                        "failedRows", failedInInicial
                ));
            } else {
            // Paso 2: Construir SQL template (una sola vez)
            StringBuilder setClause = new StringBuilder();
            for (int i = 0; i < columnsList.size(); i++) {
                if (i > 0) setClause.append(", ");
                setClause.append(columnsList.get(i)).append(" = ?");
            }

            String updateSql = "UPDATE " + tableInicial + " SET " + setClause +
                              " WHERE " + sanitizedLinkField + " = ?";

            logger.info("📝 SQL de actualización: {} columnas, procesando {} registros (sin batches)",
                       columnsList.size(), data.size());

            // Paso 3: Procesar cada fila individualmente (sin batches)
            Set<String> updatedIdentificationCodes = new HashSet<>();

            for (int i = 0; i < data.size(); i++) {
                Map<String, Object> row = data.get(i);
                try {
                    String linkValue = extractLinkValue(row, linkField, headersActualizacion);
                    if (linkValue == null || linkValue.trim().isEmpty()) {
                        failedInInicial++;
                        errors.add("Fila " + (i + 1) + ": Campo de enlace vacío");
                        continue;
                    }

                    // Preparar valores para cada columna
                    Object[] args = new Object[columnsList.size() + 1];
                    for (int j = 0; j < columnsList.size(); j++) {
                        String colName = columnsList.get(j);
                        // Buscar el header correspondiente para obtener regex y tipo de dato
                        HeaderConfiguration header = findHeaderByColumnName(inicialHeaderMap, colName);

                        // Buscar el valor usando sourceField si está configurado, si no usar nombre de columna directo
                        Object value = null;
                        if (header != null && header.getSourceField() != null && !header.getSourceField().trim().isEmpty()) {
                            // Buscar por sourceField primero (ej: IDENTITY_CODE -> documento)
                            value = findValueBySourceField(row, header.getSourceField());
                        }
                        if (value == null) {
                            value = findValueForColumn(row, colName, inicialHeaderMap);
                        }

                        // Aplicar regex si está configurado (para transformar D000080413598 -> 80413598)
                        if (value != null && header != null && header.getRegexPattern() != null && !header.getRegexPattern().trim().isEmpty()) {
                            String sourceStr = value.toString();
                            value = applyRegexTransformation(sourceStr, header.getRegexPattern(), header.getHeaderName());
                            logger.debug("🔄 Regex aplicado para {}: {} -> {}", colName, sourceStr, value);
                        }

                        // Convertir al tipo de dato correcto
                        args[j] = (value != null && header != null) ? convertValueForUpdate(value, header) : null;
                    }
                    args[columnsList.size()] = linkValue; // WHERE clause

                    // Ejecutar UPDATE individual
                    int rowsAffected = jdbcTemplate.update(updateSql, args);

                    if (rowsAffected > 0) {
                        updatedInInicial++;
                        updatedIdentificationCodes.add(linkValue);
                    } else {
                        notFoundInInicial++;
                    }

                } catch (Exception e) {
                    failedInInicial++;
                    errors.add("Fila " + (i + 1) + ": " + e.getMessage());
                    if (logger.isDebugEnabled()) {
                        logger.debug("Error en UPDATE fila {}: {}", i + 1, e.getMessage());
                    }
                }
            }

            logger.info("📊 Códigos de identificación actualizados exitosamente: {}", updatedIdentificationCodes.size());
            result.put("updatedIdentificationCodes", updatedIdentificationCodes);

            result.put("inicial", Map.of(
                    "updatedRows", updatedInInicial,
                    "notFoundRows", notFoundInInicial,
                    "failedRows", failedInInicial
            ));
            }
        }

        logger.info("✅ Fase 2 completada: {} actualizados, {} no encontrados, {} fallidos en tabla INICIAL",
                   updatedInInicial, notFoundInInicial, failedInInicial);

        result.put("inicial", Map.of(
                "updatedRows", updatedInInicial,
                "notFoundRows", notFoundInInicial,
                "failedRows", failedInInicial
        ));

        // ========== FASE 2.2: Altas y retiros de la cartera (subcarteras de una fila por deuda) ==========
        Set<String> codigosAActivar = new HashSet<>();
        Set<String> codigosAltas = new HashSet<>();
        HistorialCarteraService.ColumnasCartera columnasCartera = columnasCartera(headersInicial);
        if (columnasCartera != null && !columnsToUpdateSet.isEmpty()) {
            if (columnasCartera.cj().equalsIgnoreCase(sanitizedLinkField)) {
                List<String> columnasInsert = new ArrayList<>();
                columnasInsert.add(sanitizedLinkField);
                columnasInsert.addAll(columnsToUpdateSet);
                List<String> derivadas = columnasDerivadas(headersInicial, data, columnasInsert);
                columnasInsert.addAll(derivadas);
                List<Object[]> filasInsert = filasParaInicial(data, linkField, headersActualizacion, columnasInsert, inicialHeaderMap);

                HistorialCarteraService.Altas altas = historialCarteraService.insertarCjNuevos(
                        tableInicial, columnasInsert, filasInsert, columnasCartera.cu());
                Set<String> completados = historialCarteraService.completarVacias(
                        tableInicial, columnasInsert, filasInsert, derivadas, columnasCartera.cu());
                HistorialCarteraService.Deteccion deteccion = historialCarteraService.registrar(
                        subPortfolioId, tableInicial, columnasCartera,
                        filasArchivo(columnasInsert, filasInsert, columnasCartera), fechaArchivo);
                codigosAltas.addAll(altas.codigos());
                codigosAltas.addAll(completados);
                codigosAActivar.addAll(deteccion.codigosAActivar());
                codigosAActivar.addAll(completados);
                result.put("cartera", deteccion.resumen(altas.cjAgregados()));
            } else {
                logger.warn("Carga diaria subcartera {}: el enlace {} no es el identificador de deuda ({}); "
                        + "no se registran altas ni retiros", subPortfolioId, sanitizedLinkField, columnasCartera.cj());
            }
        }

        if (columnasCartera == null && !columnsToUpdateSet.isEmpty()) {
            Set<String> reingresados = moverCarteraDiaria(subPortfolioId, tableInicial, sanitizedLinkField, linkField, data,
                    headersInicial, headersActualizacion, inicialHeaderMap, columnsToUpdateSet, fechaArchivo, result);
            codigosAltas.addAll(reingresados);
            codigosAActivar.addAll(reingresados);
        }

        // ========== FASE 2.5: Marcar pago_cumplido segun la deuda total recibida ==========
        result.put("pagoCumplido", applyPagoCumplidoRule(
                List.of(tableInicial, tableActualizacion),
                headersInicial,
                headersActualizacion,
                inicialHeaderMap,
                sanitizedLinkField,
                linkField,
                data));

        // ========== FASE 3: Sincronizar SOLO los clientes actualizados ==========
        @SuppressWarnings("unchecked")
        Set<String> updatedLinks = (Set<String>) result.getOrDefault("updatedIdentificationCodes", new HashSet<>());
        Set<String> updatedCodes = new HashSet<>(codigosDeIdentificacion(tableInicial, headersInicial, sanitizedLinkField, updatedLinks));
        updatedCodes.addAll(codigosAltas);
        logger.info("📊 Fase 3: Sincronizando {} clientes actualizados desde tabla INICIAL", updatedCodes.size());

        if (!updatedCodes.isEmpty()) {
            try {
                // Sincronizar SOLO los clientes que fueron actualizados (sincronización selectiva)
                CustomerSyncService.SyncResult syncResult = customerSyncService.syncCustomersByIdentificationCodes(
                        subPortfolioId.longValue(),
                        LoadType.INICIAL,  // Siempre sincronizar desde INICIAL
                        updatedCodes       // Solo los códigos actualizados
                );
                logger.info("✅ Sincronización selectiva completada: {} clientes creados, {} actualizados",
                        syncResult.getCustomersCreated(), syncResult.getCustomersUpdated());

                // La inactivación de teléfonos tipificados no se reaplica aquí: la sincronización conserva el
                // estado de cada teléfono y la tipificación ya lo inactiva.

                result.put("syncCustomersCreated", syncResult.getCustomersCreated());
                result.put("syncCustomersUpdated", syncResult.getCustomersUpdated());
                if (syncResult.hasErrors()) {
                    result.put("syncErrors", syncResult.getErrors());
                }
            } catch (Exception e) {
                logger.error("❌ Error en sincronización de clientes: {}", e.getMessage(), e);
                result.put("syncError", "Error al sincronizar clientes: " + e.getMessage());
            }
        } else {
            logger.info("⚠️ No hay clientes para sincronizar (ningún registro actualizado en INICIAL)");
            result.put("syncCustomersCreated", 0);
            result.put("syncCustomersUpdated", 0);
        }

        if (!codigosAActivar.isEmpty()) {
            historialCarteraService.activar(subPortfolioId, codigosAActivar);
        }

        darEstadoInicial(subPortfolio, tableInicial, result);

        // Limpiar el set temporal del resultado
        result.remove("updatedIdentificationCodes");

        // Preparar resumen
        result.put("totalRows", data.size());
        result.put("tableActualizacion", tableActualizacion);
        result.put("tableInicial", tableInicial);

        if (!errors.isEmpty()) {
            result.put("errors", errors.size() > 20 ? errors.subList(0, 20) : errors);
            result.put("totalErrors", errors.size());
        }

        logger.info("📅 Carga diaria completada para SubPortfolio ID: {}", subPortfolioId);
        return result;
    }

    /**
     * Valor de una columna de la tabla INICIAL para una fila del archivo: por sourceField si está configurado, si no
     * por el nombre de la columna; con la regex y el tipo de su cabecera. Null si la columna no tiene cabecera.
     */
    private Object valorParaInicial(Map<String, Object> row, String colName, Map<String, HeaderConfiguration> inicialHeaderMap) {
        HeaderConfiguration header = findHeaderByColumnName(inicialHeaderMap, colName);
        Object value = null;
        if (header != null && header.getSourceField() != null && !header.getSourceField().trim().isEmpty()) {
            value = findValueBySourceField(row, header.getSourceField());
        }
        if (value == null) {
            value = findValueForColumn(row, colName, inicialHeaderMap);
        }
        if (value != null && header != null && header.getRegexPattern() != null && !header.getRegexPattern().trim().isEmpty()) {
            value = applyRegexTransformation(value.toString(), header.getRegexPattern(), header.getHeaderName());
        }
        return (value != null && header != null) ? convertValueForUpdate(value, header) : null;
    }

    /**
     * Filas del archivo con sus valores para la tabla INICIAL, en el orden de columnas; columnas[0] es el enlace.
     * Las filas sin enlace se omiten (la Fase 2 ya las cuenta como fallidas).
     */
    private List<Object[]> filasParaInicial(List<Map<String, Object>> data, String linkField,
                                            List<HeaderConfiguration> headersActualizacion, List<String> columnas,
                                            Map<String, HeaderConfiguration> inicialHeaderMap) {
        List<Object[]> filas = new ArrayList<>();
        for (Map<String, Object> row : data) {
            String linkValue = extractLinkValue(row, linkField, headersActualizacion);
            if (linkValue == null || linkValue.trim().isEmpty()) {
                continue;
            }
            Object[] valores = new Object[columnas.size()];
            valores[0] = linkValue.trim();
            for (int j = 1; j < columnas.size(); j++) {
                valores[j] = valorParaInicial(row, columnas.get(j), inicialHeaderMap);
            }
            filas.add(valores);
        }
        return filas;
    }

    /**
     * Columnas de la tabla INICIAL que se derivan de otra columna del archivo (campo origen), como DOCUMENTO desde
     * NRO_DOCUMENTO. El archivo no las trae con su nombre, así que no están en las columnas de la Fase 2; sin ellas
     * un CJ nuevo entra sin documento y su cliente no se crea al sincronizar.
     */
    private List<String> columnasDerivadas(List<HeaderConfiguration> headersInicial, List<Map<String, Object>> data,
                                           List<String> incluidas) {
        Set<String> yaIncluidas = new HashSet<>();
        for (String c : incluidas) {
            yaIncluidas.add(c.toLowerCase());
        }
        List<String> derivadas = new ArrayList<>();
        for (HeaderConfiguration h : headersInicial) {
            String origen = h.getSourceField();
            if (origen == null || origen.isBlank()) {
                continue;
            }
            String columna = sanitizeColumnName(h.getHeaderName());
            if (!yaIncluidas.add(columna.toLowerCase())) {
                continue;
            }
            if (data.stream().anyMatch(row -> findValueBySourceField(row, origen) != null)) {
                derivadas.add(columna);
            }
        }
        return derivadas;
    }

    private static List<HistorialCarteraService.FilaArchivo> filasArchivo(List<String> columnas, List<Object[]> filas,
                                                                         HistorialCarteraService.ColumnasCartera col) {
        int iCj = columnas.indexOf(col.cj());
        int iCu = columnas.indexOf(col.cu());
        int iDoc = col.documento() != null ? columnas.indexOf(col.documento()) : -1;
        List<HistorialCarteraService.FilaArchivo> salida = new ArrayList<>();
        for (Object[] f : filas) {
            salida.add(new HistorialCarteraService.FilaArchivo(
                    iCj >= 0 ? Objects.toString(f[iCj], null) : null,
                    iCu >= 0 ? Objects.toString(f[iCu], null) : null,
                    iDoc >= 0 ? Objects.toString(f[iDoc], null) : null));
        }
        return salida;
    }

    /**
     * Columnas de la tabla INICIAL que usa el historial de cartera, por su definición de campo. Null si la subcartera
     * no enlaza el identificador de deuda o el código del cliente: es de una fila por cliente y no lleva historial.
     */
    private HistorialCarteraService.ColumnasCartera columnasCartera(List<HeaderConfiguration> headersInicial) {
        Map<String, String> porCodigo = new HashMap<>();
        for (HeaderConfiguration h : headersInicial) {
            if (h.getFieldDefinition() != null && h.getFieldDefinition().getFieldCode() != null) {
                porCodigo.putIfAbsent(h.getFieldDefinition().getFieldCode().toLowerCase(), sanitizeColumnName(h.getHeaderName()));
            }
        }
        String cj = porCodigo.get(CAMPO_IDENTIFICADOR_DEUDA);
        String cu = porCodigo.get("codigo_identificacion");
        if (cj == null || cu == null) {
            return null;
        }
        return new HistorialCarteraService.ColumnasCartera(cj, cu, porCodigo.get("documento"),
                porCodigo.get("tipo_producto"), porCodigo.get("moneda"), porCodigo.get("monto_capital"),
                porCodigo.get("deuda_total_actual"));
    }

    /**
     * Fase 2.5 de la carga diaria: marca pago_cumplido = 1 para los registros que llegan con la deuda
     * total en cero o negativa, y lo devuelve a 0 cuando el cliente vuelve a tener deuda.
     *
     * La columna de deuda se resuelve por la definicion de campo "deuda_total_actual" (Deuda total
     * actual a pagar) y no por el nombre de la cabecera, para no depender de como se llame en cada cartera.
     * La marca solo se escribe sobre las tablas que ya tienen la columna pago_cumplido: aqui no se crea
     * ninguna columna, asi que su presencia es lo que habilita la regla en cada subcartera. Las filas que
     * no llegan en el archivo, o que llegan sin valor de deuda, no se tocan.
     */
    private Map<String, Object> applyPagoCumplidoRule(List<String> targetTables,
                                                      List<HeaderConfiguration> headersInicial,
                                                      List<HeaderConfiguration> headersActualizacion,
                                                      Map<String, HeaderConfiguration> inicialHeaderMap,
                                                      String sanitizedLinkField,
                                                      String linkField,
                                                      List<Map<String, Object>> data) {
        Map<String, Object> resumen = new LinkedHashMap<>();

        HeaderConfiguration debtHeader = headersInicial.stream()
                .filter(h -> h.getFieldDefinition() != null
                        && CAMPO_DEUDA_TOTAL.equalsIgnoreCase(h.getFieldDefinition().getFieldCode()))
                .findFirst()
                .orElse(null);

        if (debtHeader == null) {
            logger.warn("No se aplico la regla de pago cumplido: ninguna cabecera INICIAL esta enlazada a la definicion de campo '{}'",
                    CAMPO_DEUDA_TOTAL);
            resumen.put("aplicado", false);
            resumen.put("motivo", "Ninguna cabecera de carga inicial esta enlazada a la definicion de campo '" + CAMPO_DEUDA_TOTAL + "'");
            return resumen;
        }

        String debtColumn = sanitizeColumnName(debtHeader.getHeaderName());
        logger.info("Regla de pago cumplido: columna de deuda total = {} (definicion '{}')", debtColumn, CAMPO_DEUDA_TOTAL);

        // Si un mismo codigo llega repetido en el archivo, manda la ultima fila.
        Map<String, Boolean> flagPorLink = new LinkedHashMap<>();
        int sinValorDeDeuda = 0;

        for (Map<String, Object> row : data) {
            String linkValue = extractLinkValue(row, linkField, headersActualizacion);
            if (linkValue == null || linkValue.trim().isEmpty()) {
                continue;
            }

            BigDecimal deuda = extractDebtValue(row, debtHeader, debtColumn, inicialHeaderMap);
            if (deuda == null) {
                sinValorDeDeuda++;
                continue;
            }

            flagPorLink.put(linkValue.trim(), deuda.compareTo(BigDecimal.ZERO) <= 0);
        }

        Set<String> sinDeuda = new LinkedHashSet<>();
        Set<String> conDeuda = new LinkedHashSet<>();
        for (Map.Entry<String, Boolean> entry : flagPorLink.entrySet()) {
            (entry.getValue() ? sinDeuda : conDeuda).add(entry.getKey());
        }

        resumen.put("columnaDeuda", debtColumn);
        resumen.put("codigosEnCeroOMenos", sinDeuda.size());
        resumen.put("codigosConDeuda", conDeuda.size());
        resumen.put("filasSinValorDeDeuda", sinValorDeDeuda);

        Map<String, Object> porTabla = new LinkedHashMap<>();
        for (String table : targetTables) {
            Set<String> columnas = loadTableColumns(table);

            if (!columnas.contains(COLUMNA_PAGO_CUMPLIDO)) {
                logger.info("La tabla {} no tiene la columna {}; se omite la marca de pago cumplido", table, COLUMNA_PAGO_CUMPLIDO);
                porTabla.put(table, Map.of("aplicado", false,
                        "motivo", "La tabla no tiene la columna " + COLUMNA_PAGO_CUMPLIDO));
                continue;
            }
            if (!columnas.contains(sanitizedLinkField.toLowerCase())) {
                logger.warn("La tabla {} no tiene la columna de enlace {}; se omite la marca de pago cumplido", table, sanitizedLinkField);
                porTabla.put(table, Map.of("aplicado", false,
                        "motivo", "La tabla no tiene la columna de enlace " + sanitizedLinkField));
                continue;
            }

            int marcados = updatePagoCumplido(table, sanitizedLinkField, sinDeuda, 1);
            int desmarcados = updatePagoCumplido(table, sanitizedLinkField, conDeuda, 0);
            logger.info("pago_cumplido en {}: {} marcados en 1, {} devueltos a 0", table, marcados, desmarcados);
            porTabla.put(table, Map.of("aplicado", true, "marcados", marcados, "desmarcados", desmarcados));
        }

        resumen.put("aplicado", true);
        resumen.put("tablas", porTabla);
        return resumen;
    }

    /**
     * Obtiene el valor de deuda total de una fila del archivo, usando la misma resolucion
     * (sourceField -> nombre de columna -> regex -> tipo de dato) con la que ese valor se escribe en la
     * tabla INICIAL, para que la marca y el dato guardado no puedan discrepar.
     */
    private BigDecimal extractDebtValue(Map<String, Object> row, HeaderConfiguration debtHeader,
                                        String debtColumn, Map<String, HeaderConfiguration> inicialHeaderMap) {
        Object value = null;
        if (debtHeader.getSourceField() != null && !debtHeader.getSourceField().trim().isEmpty()) {
            value = findValueBySourceField(row, debtHeader.getSourceField());
        }
        if (value == null) {
            value = findValueForColumn(row, debtColumn, inicialHeaderMap);
        }
        if (value == null) {
            return null;
        }

        if (debtHeader.getRegexPattern() != null && !debtHeader.getRegexPattern().trim().isEmpty()) {
            value = applyRegexTransformation(value.toString(), debtHeader.getRegexPattern(), debtHeader.getHeaderName());
            if (value == null) {
                return null;
            }
        }

        Object converted = convertValueForUpdate(value, debtHeader);
        if (converted == null) {
            return null;
        }
        if (converted instanceof BigDecimal decimal) {
            return decimal;
        }
        if (converted instanceof Number numero) {
            return new BigDecimal(numero.toString());
        }

        String texto = converted.toString().trim();
        if (texto.isEmpty()) {
            return null;
        }
        try {
            return new BigDecimal(texto);
        } catch (NumberFormatException e) {
            try {
                return new BigDecimal(texto.replace(",", ""));
            } catch (NumberFormatException ignored) {
                logger.debug("Valor de deuda no numerico ('{}') en la columna {}", texto, debtColumn);
                return null;
            }
        }
    }

    /**
     * Escribe pago_cumplido en lotes, solo sobre los registros cuyo valor realmente cambia.
     */
    private int updatePagoCumplido(String tableName, String linkColumn, Set<String> links, int valor) {
        if (links.isEmpty()) {
            return 0;
        }

        String safeTable = validateAndSanitizeTableName(tableName);
        String safeLink = sanitizeColumnName(linkColumn);
        List<String> pendientes = new ArrayList<>(links);
        int total = 0;

        for (int desde = 0; desde < pendientes.size(); desde += PAGO_CUMPLIDO_CHUNK) {
            List<String> lote = pendientes.subList(desde, Math.min(desde + PAGO_CUMPLIDO_CHUNK, pendientes.size()));
            String placeholders = String.join(",", Collections.nCopies(lote.size(), "?"));
            String sql = "UPDATE " + safeTable + " SET `" + COLUMNA_PAGO_CUMPLIDO + "` = ?"
                    + " WHERE `" + safeLink + "` IN (" + placeholders + ")"
                    + " AND (`" + COLUMNA_PAGO_CUMPLIDO + "` IS NULL OR `" + COLUMNA_PAGO_CUMPLIDO + "` <> ?)";

            Object[] args = new Object[lote.size() + 2];
            args[0] = valor;
            for (int i = 0; i < lote.size(); i++) {
                args[i + 1] = lote.get(i);
            }
            args[args.length - 1] = valor;

            total += jdbcTemplate.update(sql, args);
        }
        return total;
    }

    /**
     * Fase 1.5 de la carga diaria: registra el día en que el cliente pasa de NO CONTENIDO a CONTENIDO.
     *
     * Para los códigos que llegan CONTENIDO en el archivo, escribe fecha_contencion = FECHA_PROCESO de su fila
     * solo si en la tabla INICIAL siguen NO CONTENIDO y todavía no tienen fecha; por eso corre antes de que la
     * Fase 2 actualice la contención. Quien ya estaba CONTENIDO (o sin marca) queda sin fecha: venía contenido.
     * La fecha nunca se vuelve a tocar.
     *
     * Igual que pago_cumplido, solo se escribe en las tablas que ya tienen la columna fecha_contencion: su
     * presencia (cabecera FECHA_CONTENCION en la carga inicial) es lo que habilita la regla en cada subcartera.
     * La columna de contención se resuelve por la definición de campo "estado_contencion" o, si no está
     * enlazada, por la cabecera CONTENCION.
     */
    private Map<String, Object> applyFechaContencionRule(String tableInicial,
                                                         List<HeaderConfiguration> headersInicial,
                                                         Map<String, HeaderConfiguration> inicialHeaderMap,
                                                         String sanitizedLinkField,
                                                         String linkField,
                                                         List<HeaderConfiguration> headersActualizacion,
                                                         List<Map<String, Object>> data) {
        Map<String, Object> resumen = new LinkedHashMap<>();

        Set<String> columnas = loadTableColumns(tableInicial);
        if (!columnas.contains(COLUMNA_FECHA_CONTENCION)) {
            resumen.put("aplicado", false);
            resumen.put("motivo", "La tabla no tiene la columna " + COLUMNA_FECHA_CONTENCION);
            return resumen;
        }

        HeaderConfiguration contencionHeader = headersInicial.stream()
                .filter(h -> h.getFieldDefinition() != null
                        && CAMPO_CONTENCION.equalsIgnoreCase(h.getFieldDefinition().getFieldCode()))
                .findFirst()
                .orElseGet(() -> headersInicial.stream()
                        .filter(h -> COLUMNA_CONTENCION.equalsIgnoreCase(sanitizeColumnName(h.getHeaderName())))
                        .findFirst()
                        .orElse(null));
        if (contencionHeader == null) {
            logger.warn("No se aplico la regla de fecha de contencion en {}: no hay cabecera de contencion en la carga inicial",
                    tableInicial);
            resumen.put("aplicado", false);
            resumen.put("motivo", "No hay cabecera de contención en la carga inicial");
            return resumen;
        }
        String contencionColumn = sanitizeColumnName(contencionHeader.getHeaderName());
        if (!columnas.contains(contencionColumn.toLowerCase()) || !columnas.contains(sanitizedLinkField.toLowerCase())) {
            resumen.put("aplicado", false);
            resumen.put("motivo", "La tabla no tiene la columna " + contencionColumn + " o la de enlace " + sanitizedLinkField);
            return resumen;
        }

        // Códigos que llegan CONTENIDO, agrupados por su FECHA_PROCESO (si un código se repite, manda la última fila)
        LocalDate hoy = LocalDate.now();
        Map<String, LocalDate> fechaPorLink = new LinkedHashMap<>();
        int sinFechaProceso = 0;
        for (Map<String, Object> row : data) {
            String linkValue = extractLinkValue(row, linkField, headersActualizacion);
            if (linkValue == null || linkValue.trim().isEmpty()) {
                continue;
            }
            Object contencion = contencionHeader.getSourceField() != null && !contencionHeader.getSourceField().isBlank()
                    ? findValueBySourceField(row, contencionHeader.getSourceField()) : null;
            if (contencion == null) {
                contencion = findValueForColumn(row, contencionColumn, inicialHeaderMap);
            }
            if (contencion == null || !CONTENIDO.equalsIgnoreCase(contencion.toString().trim())) {
                fechaPorLink.remove(linkValue.trim());
                continue;
            }
            LocalDate fecha = fechaProceso(findValueForColumn(row, COLUMNA_FECHA_PROCESO, inicialHeaderMap), hoy);
            if (fecha == null) {
                sinFechaProceso++;
                fecha = hoy;
            }
            fechaPorLink.put(linkValue.trim(), fecha);
        }

        Map<LocalDate, List<String>> linksPorFecha = new TreeMap<>();
        fechaPorLink.forEach((link, fecha) -> linksPorFecha.computeIfAbsent(fecha, f -> new ArrayList<>()).add(link));

        String safeTable = validateAndSanitizeTableName(tableInicial);
        String safeLink = sanitizeColumnName(sanitizedLinkField);
        int marcados = 0;
        for (Map.Entry<LocalDate, List<String>> entry : linksPorFecha.entrySet()) {
            List<String> links = entry.getValue();
            for (int desde = 0; desde < links.size(); desde += PAGO_CUMPLIDO_CHUNK) {
                List<String> lote = links.subList(desde, Math.min(desde + PAGO_CUMPLIDO_CHUNK, links.size()));
                String placeholders = String.join(",", Collections.nCopies(lote.size(), "?"));
                String sql = "UPDATE " + safeTable + " SET `" + COLUMNA_FECHA_CONTENCION + "` = ?"
                        + " WHERE `" + safeLink + "` IN (" + placeholders + ")"
                        + " AND `" + COLUMNA_FECHA_CONTENCION + "` IS NULL"
                        + " AND UPPER(TRIM(`" + contencionColumn + "`)) = ?";
                Object[] args = new Object[lote.size() + 2];
                args[0] = java.sql.Date.valueOf(entry.getKey());
                for (int i = 0; i < lote.size(); i++) {
                    args[i + 1] = lote.get(i);
                }
                args[args.length - 1] = NO_CONTENIDO;
                marcados += jdbcTemplate.update(sql, args);
            }
        }

        logger.info("fecha_contencion en {}: {} codigos llegan CONTENIDO, {} pasaron de NO CONTENIDO a CONTENIDO (fechas: {})",
                tableInicial, fechaPorLink.size(), marcados, linksPorFecha.keySet());
        resumen.put("aplicado", true);
        resumen.put("codigosContenidos", fechaPorLink.size());
        resumen.put("pasaronAContenido", marcados);
        resumen.put("fechas", linksPorFecha.keySet().stream().map(LocalDate::toString).toList());
        resumen.put("filasSinFechaProceso", sinFechaProceso);
        return resumen;
    }

    /**
     * Compara la fecha del nombre del archivo con las FECHA_PROCESO de sus filas.
     * Devuelve el aviso si alguna es distinta; null si coinciden o si el archivo no trae FECHA_PROCESO.
     */
    private String checkFechaProcesoMatchesFileDate(List<Map<String, Object>> data, LocalDate fechaArchivo,
                                                    Map<String, HeaderConfiguration> inicialHeaderMap) {
        LocalDate hoy = LocalDate.now();
        Set<LocalDate> distintas = new TreeSet<>();
        for (Map<String, Object> row : data) {
            LocalDate fecha = fechaProceso(findValueForColumn(row, COLUMNA_FECHA_PROCESO, inicialHeaderMap), hoy);
            if (fecha != null && !fecha.equals(fechaArchivo)) {
                distintas.add(fecha);
            }
        }
        if (distintas.isEmpty()) {
            return null;
        }
        List<String> muestra = distintas.stream().limit(5).map(LocalDate::toString).toList();
        return "La fecha del nombre del archivo (" + fechaArchivo + ") no coincide con la FECHA_PROCESO de los datos ("
                + String.join(", ", muestra) + (distintas.size() > muestra.size() ? ", ..." : "") + ")";
    }

    /**
     * FECHA_PROCESO de una fila del archivo diario. Si es ambigua (9/2/2026 puede ser 9 de febrero o 2 de
     * setiembre) se queda con la lectura que no pasa de hoy y está más cerca de hoy. null si no se puede leer.
     */
    private LocalDate fechaProceso(Object valor, LocalDate hoy) {
        if (valor == null) {
            return null;
        }
        if (valor instanceof LocalDate fecha) {
            return fecha;
        }
        if (valor instanceof java.time.LocalDateTime fechaHora) {
            return fechaHora.toLocalDate();
        }
        if (valor instanceof java.util.Date fecha) {
            return new java.sql.Date(fecha.getTime()).toLocalDate();
        }
        if (valor instanceof Number serial) {
            // Fecha de Excel como número de serie
            return LocalDate.of(1899, 12, 30).plusDays(serial.longValue());
        }
        String texto = valor.toString().trim();
        if (texto.isEmpty()) {
            return null;
        }
        List<LocalDate> lecturas = new ArrayList<>();
        try {
            lecturas.add(DateParserUtil.parseFlexibleDate(texto, null));
        } catch (IllegalArgumentException e) {
            logger.debug("FECHA_PROCESO no se pudo leer: '{}'", texto);
        }
        java.util.regex.Matcher m = java.util.regex.Pattern.compile("^(\\d{1,2})/(\\d{1,2})/(\\d{4})").matcher(texto);
        if (m.find()) {
            try {
                lecturas.add(LocalDate.of(Integer.parseInt(m.group(3)), Integer.parseInt(m.group(1)), Integer.parseInt(m.group(2))));
            } catch (java.time.DateTimeException ignored) {
                // No es mes/día
            }
        }
        return lecturas.stream()
                .filter(f -> !f.isAfter(hoy))
                .max(Comparator.naturalOrder())
                .orElse(lecturas.isEmpty() ? null : lecturas.get(0));
    }

    private void reapplyInvalidPhoneContactInactivation(SubPortfolio subPortfolio) {
        Integer tenantId = subPortfolio.getTenant() != null ? subPortfolio.getTenant().getId() : null;
        Integer portfolioId = subPortfolio.getPortfolio() != null ? subPortfolio.getPortfolio().getId() : null;
        Integer subPortfolioId = subPortfolio.getId();

        if (tenantId == null || portfolioId == null || subPortfolioId == null) {
            logger.warn("No se pudo reaplicar la inactivación de contactos inválidos por jerarquía incompleta de subcartera");
            return;
        }

        logger.info(
            "Reaplicando inactivación de telefonos tipificados como fallecido/equivocado para tenant={}, cartera={}, subcartera={}",
            tenantId,
            portfolioId,
            subPortfolioId
        );
        contactMethodRepository.inactivateTipifiedInvalidPhoneContacts(tenantId, portfolioId, subPortfolioId);
    }

    /**
     * Extrae el valor del campo de enlace de una fila
     */
    private String extractLinkValue(Map<String, Object> row, String linkField, List<HeaderConfiguration> headers) {
        // Buscar directamente en el row
        for (Map.Entry<String, Object> entry : row.entrySet()) {
            String key = entry.getKey();
            if (key.equalsIgnoreCase(linkField) ||
                sanitizeColumnName(key).equalsIgnoreCase(linkField)) {
                Object value = entry.getValue();
                return value != null ? value.toString().trim() : null;
            }
        }

        // Buscar por sourceField en las cabeceras
        for (HeaderConfiguration header : headers) {
            if (sanitizeColumnName(header.getHeaderName()).equalsIgnoreCase(linkField)) {
                String sourceField = header.getSourceField();
                if (sourceField != null && !sourceField.trim().isEmpty()) {
                    Object value = row.get(sourceField);
                    if (value == null) {
                        // Buscar case-insensitive
                        for (Map.Entry<String, Object> entry : row.entrySet()) {
                            if (entry.getKey().equalsIgnoreCase(sourceField)) {
                                value = entry.getValue();
                                break;
                            }
                        }
                    }
                    return value != null ? value.toString().trim() : null;
                }
            }
        }

        return null;
    }

    /**
     * Busca el valor de una columna en una fila de datos.
     * Intenta múltiples variaciones del nombre de columna (original, sanitizado, case-insensitive).
     */
    private Object findValueForColumn(Map<String, Object> row, String columnName,
                                       Map<String, HeaderConfiguration> headerMap) {
        // Buscar directamente
        for (Map.Entry<String, Object> entry : row.entrySet()) {
            String key = entry.getKey();
            String sanitizedKey = sanitizeColumnName(key);

            if (sanitizedKey.equalsIgnoreCase(columnName)) {
                return entry.getValue();
            }
        }

        // Buscar por sourceField en las cabeceras
        for (Map.Entry<String, HeaderConfiguration> headerEntry : headerMap.entrySet()) {
            HeaderConfiguration header = headerEntry.getValue();
            if (sanitizeColumnName(header.getHeaderName()).equalsIgnoreCase(columnName)) {
                String sourceField = header.getSourceField();
                if (sourceField != null && !sourceField.trim().isEmpty()) {
                    // Buscar el valor usando sourceField
                    for (Map.Entry<String, Object> entry : row.entrySet()) {
                        if (entry.getKey().equalsIgnoreCase(sourceField) ||
                            entry.getKey().equalsIgnoreCase(header.getHeaderName())) {
                            return entry.getValue();
                        }
                    }
                }
            }
        }

        return null;
    }

    /**
     * Columnas de origen de una cabecera derivada. Una sola, o varias unidas con «+» en el orden en que
     * se concatenan (p. ej. PRIMER_NOMBRE+SEGUNDO_NOMBRE+APELLIDO_PATERNO+APELLIDO_MATERNO).
     */
    private List<String> columnasOrigen(String sourceField) {
        if (sourceField == null) {
            return List.of();
        }
        return Arrays.stream(sourceField.split(java.util.regex.Pattern.quote(SEPARADOR_ORIGEN)))
                .map(String::trim)
                .filter(c -> !c.isEmpty())
                .toList();
    }

    /** La cabecera derivada se carga si alguna de sus columnas de origen viene en el archivo. */
    private boolean origenEnArchivo(Set<String> columnasArchivo, String sourceField) {
        return columnasOrigen(sourceField).stream()
                .anyMatch(c -> columnasArchivo.contains(normalizeHeaderName(c)));
    }

    /** Valor de origen de una cabecera derivada: el de su columna, o la unión de varias. */
    private Object valorDeOrigen(Map<String, Object> row, String sourceField) {
        return columnasOrigen(sourceField).size() > 1
                ? valorCompuesto(row, sourceField)
                : getValueFromRowData(row, sourceField);
    }

    /**
     * Une los valores no vacíos de varias columnas de origen con un espacio, en el orden configurado.
     * Si todas vienen vacías el resultado es null, igual que una columna de origen vacía.
     */
    private Object valorCompuesto(Map<String, Object> row, String sourceField) {
        String unido = columnasOrigen(sourceField).stream()
                .map(c -> findValueBySourceField(row, c))
                .filter(Objects::nonNull)
                .map(v -> v.toString().trim())
                .filter(v -> !v.isEmpty())
                .collect(Collectors.joining(" "));
        return unido.isEmpty() ? null : unido;
    }

    /**
     * Busca un valor en la fila usando el sourceField especificado.
     * Útil para campos transformados donde el sourceField indica la columna origen (ej: IDENTITY_CODE -> documento)
     */
    private Object findValueBySourceField(Map<String, Object> row, String sourceField) {
        if (sourceField == null || sourceField.trim().isEmpty()) {
            return null;
        }
        if (columnasOrigen(sourceField).size() > 1) {
            return valorCompuesto(row, sourceField);
        }

        // Buscar el valor directamente por sourceField
        for (Map.Entry<String, Object> entry : row.entrySet()) {
            String key = entry.getKey();
            if (key.equalsIgnoreCase(sourceField) ||
                key.equalsIgnoreCase(sourceField.trim()) ||
                sanitizeColumnName(key).equalsIgnoreCase(sanitizeColumnName(sourceField))) {
                return entry.getValue();
            }
        }

        return null;
    }

    /**
     * Busca la configuración de cabecera por nombre de columna sanitizado.
     */
    private HeaderConfiguration findHeaderByColumnName(Map<String, HeaderConfiguration> headerMap, String columnName) {
        for (Map.Entry<String, HeaderConfiguration> entry : headerMap.entrySet()) {
            HeaderConfiguration header = entry.getValue();
            if (sanitizeColumnName(header.getHeaderName()).equalsIgnoreCase(columnName)) {
                return header;
            }
        }
        return null;
    }

    // ==================== Import from SubPortfolio ====================

    @Override
    @Transactional(readOnly = true)
    public ImportPreviewResult previewImportFromSubPortfolio(Integer targetSubPortfolioId,
                                                              Integer sourceSubPortfolioId,
                                                              LoadType loadType) {
        // Validaciones
        if (targetSubPortfolioId == null || sourceSubPortfolioId == null) {
            throw new IllegalArgumentException("Los IDs de subcartera origen y destino son obligatorios");
        }
        if (loadType == null) {
            throw new IllegalArgumentException("El tipo de carga es obligatorio");
        }
        if (targetSubPortfolioId.equals(sourceSubPortfolioId)) {
            throw new IllegalArgumentException("La subcartera origen y destino no pueden ser la misma");
        }

        // Obtener subcarteras
        SubPortfolio sourceSubPortfolio = subPortfolioRepository.findById(sourceSubPortfolioId)
                .orElseThrow(() -> new IllegalArgumentException("Subcartera origen no encontrada: " + sourceSubPortfolioId));
        SubPortfolio targetSubPortfolio = subPortfolioRepository.findById(targetSubPortfolioId)
                .orElseThrow(() -> new IllegalArgumentException("Subcartera destino no encontrada: " + targetSubPortfolioId));

        // Obtener cabeceras de origen y destino
        List<HeaderConfiguration> sourceHeaders = headerConfigurationRepository
                .findBySubPortfolioAndLoadType(sourceSubPortfolio, loadType);
        List<HeaderConfiguration> targetHeaders = headerConfigurationRepository
                .findBySubPortfolioAndLoadType(targetSubPortfolio, loadType);

        // Crear set de nombres de cabeceras destino para búsqueda rápida
        Set<String> targetHeaderNames = new HashSet<>();
        Map<String, HeaderConfiguration> targetHeaderMap = new HashMap<>();
        for (HeaderConfiguration header : targetHeaders) {
            String normalizedName = header.getHeaderName().toLowerCase().trim();
            targetHeaderNames.add(normalizedName);
            targetHeaderMap.put(normalizedName, header);
        }

        // Clasificar cabeceras
        List<HeaderPreviewItem> headersToImport = new ArrayList<>();
        List<ConflictItem> conflicts = new ArrayList<>();

        for (HeaderConfiguration sourceHeader : sourceHeaders) {
            String normalizedName = sourceHeader.getHeaderName().toLowerCase().trim();
            int aliasCount = sourceHeader.getAliases() != null ? sourceHeader.getAliases().size() : 0;

            if (targetHeaderNames.contains(normalizedName)) {
                // Conflicto: existe en destino
                HeaderConfiguration targetHeader = targetHeaderMap.get(normalizedName);
                conflicts.add(new ConflictItem(
                        sourceHeader.getHeaderName(),
                        sourceHeader.getDisplayLabel(),
                        targetHeader.getDisplayLabel()
                ));
            } else {
                // Nueva cabecera a importar
                Integer fieldDefId = sourceHeader.getFieldDefinition() != null
                    ? sourceHeader.getFieldDefinition().getId()
                    : null;
                headersToImport.add(new HeaderPreviewItem(
                        sourceHeader.getHeaderName(),
                        sourceHeader.getDataType(),
                        sourceHeader.getDisplayLabel(),
                        aliasCount > 0,
                        aliasCount,
                        fieldDefId,
                        sourceHeader.getFormat(),
                        sourceHeader.getRequired() != null && sourceHeader.getRequired() == 1,
                        sourceHeader.getSourceField(),
                        sourceHeader.getRegexPattern()
                ));
            }
        }

        return new ImportPreviewResult(
                sourceSubPortfolioId,
                sourceSubPortfolio.getSubPortfolioName(),
                targetSubPortfolioId,
                targetSubPortfolio.getSubPortfolioName(),
                loadType,
                headersToImport,
                conflicts,
                headersToImport.size(),
                conflicts.size()
        );
    }

    @Override
    @Transactional
    public ImportResult importFromSubPortfolio(Integer targetSubPortfolioId,
                                                Integer sourceSubPortfolioId,
                                                LoadType loadType,
                                                String conflictResolution,
                                                List<String> headersToReplace) {
        // Validaciones
        if (targetSubPortfolioId == null || sourceSubPortfolioId == null) {
            throw new IllegalArgumentException("Los IDs de subcartera origen y destino son obligatorios");
        }
        if (loadType == null) {
            throw new IllegalArgumentException("El tipo de carga es obligatorio");
        }
        if (conflictResolution == null || conflictResolution.trim().isEmpty()) {
            throw new IllegalArgumentException("La resolución de conflictos es obligatoria");
        }
        if (targetSubPortfolioId.equals(sourceSubPortfolioId)) {
            throw new IllegalArgumentException("La subcartera origen y destino no pueden ser la misma");
        }

        // Normalizar conflictResolution
        String resolution = conflictResolution.toUpperCase().trim();
        if (!resolution.equals("SKIP") && !resolution.equals("REPLACE") && !resolution.equals("SELECTIVE")) {
            throw new IllegalArgumentException("Resolución de conflictos inválida: " + conflictResolution + ". Use SKIP, REPLACE o SELECTIVE");
        }

        // Obtener subcarteras
        SubPortfolio sourceSubPortfolio = subPortfolioRepository.findById(sourceSubPortfolioId)
                .orElseThrow(() -> new IllegalArgumentException("Subcartera origen no encontrada: " + sourceSubPortfolioId));
        SubPortfolio targetSubPortfolio = subPortfolioRepository.findById(targetSubPortfolioId)
                .orElseThrow(() -> new IllegalArgumentException("Subcartera destino no encontrada: " + targetSubPortfolioId));

        // Obtener cabeceras de origen y destino
        List<HeaderConfiguration> sourceHeaders = headerConfigurationRepository
                .findBySubPortfolioAndLoadType(sourceSubPortfolio, loadType);
        List<HeaderConfiguration> targetHeaders = headerConfigurationRepository
                .findBySubPortfolioAndLoadType(targetSubPortfolio, loadType);

        // Crear map de cabeceras destino
        Map<String, HeaderConfiguration> targetHeaderMap = new HashMap<>();
        for (HeaderConfiguration header : targetHeaders) {
            targetHeaderMap.put(header.getHeaderName().toLowerCase().trim(), header);
        }

        // Crear set de headers a reemplazar (normalizado)
        Set<String> headersToReplaceSet = new HashSet<>();
        if (headersToReplace != null) {
            for (String h : headersToReplace) {
                headersToReplaceSet.add(h.toLowerCase().trim());
            }
        }

        int headersImported = 0;
        int headersSkipped = 0;
        int headersReplaced = 0;
        int aliasesImported = 0;
        List<String> errors = new ArrayList<>();

        for (HeaderConfiguration sourceHeader : sourceHeaders) {
            String normalizedName = sourceHeader.getHeaderName().toLowerCase().trim();
            HeaderConfiguration existingTarget = targetHeaderMap.get(normalizedName);

            try {
                if (existingTarget != null) {
                    // Hay conflicto
                    boolean shouldReplace = false;

                    if (resolution.equals("REPLACE")) {
                        shouldReplace = true;
                    } else if (resolution.equals("SELECTIVE")) {
                        shouldReplace = headersToReplaceSet.contains(normalizedName);
                    }
                    // SKIP: shouldReplace = false

                    if (shouldReplace) {
                        // Eliminar cabecera existente (cascade elimina aliases)
                        headerConfigurationRepository.delete(existingTarget);
                        headerConfigurationRepository.flush();

                        // Copiar cabecera de origen
                        int aliasesCopied = copyHeaderConfiguration(sourceHeader, targetSubPortfolio, loadType);
                        headersReplaced++;
                        aliasesImported += aliasesCopied;
                    } else {
                        headersSkipped++;
                    }
                } else {
                    // No hay conflicto, copiar directamente
                    int aliasesCopied = copyHeaderConfiguration(sourceHeader, targetSubPortfolio, loadType);
                    headersImported++;
                    aliasesImported += aliasesCopied;
                }
            } catch (Exception e) {
                errors.add("Error al importar cabecera '" + sourceHeader.getHeaderName() + "': " + e.getMessage());
                logger.error("Error al importar cabecera '{}': {}", sourceHeader.getHeaderName(), e.getMessage());
            }
        }

        logger.info("Importación de cabeceras completada: {} importadas, {} reemplazadas, {} omitidas, {} aliases, {} errores",
                headersImported, headersReplaced, headersSkipped, aliasesImported, errors.size());

        return new ImportResult(
                errors.isEmpty(),
                headersImported,
                headersSkipped,
                headersReplaced,
                aliasesImported,
                errors
        );
    }

    /**
     * Copia una configuración de cabecera de origen a la subcartera destino, incluyendo aliases.
     *
     * @param sourceHeader Cabecera origen a copiar
     * @param targetSubPortfolio Subcartera destino
     * @param loadType Tipo de carga
     * @return Número de aliases copiados
     */
    private int copyHeaderConfiguration(HeaderConfiguration sourceHeader, SubPortfolio targetSubPortfolio, LoadType loadType) {
        HeaderConfiguration newHeader;

        if (sourceHeader.getFieldDefinition() != null) {
            // Cabecera vinculada al catálogo
            newHeader = new HeaderConfiguration(
                    targetSubPortfolio,
                    sourceHeader.getFieldDefinition(),
                    sourceHeader.getHeaderName(),
                    sourceHeader.getDisplayLabel(),
                    sourceHeader.getFormat(),
                    sourceHeader.getRequired(),
                    loadType
            );
        } else {
            // Cabecera personalizada
            newHeader = new HeaderConfiguration(
                    targetSubPortfolio,
                    sourceHeader.getHeaderName(),
                    sourceHeader.getDataType(),
                    sourceHeader.getDisplayLabel(),
                    sourceHeader.getFormat(),
                    sourceHeader.getRequired(),
                    loadType
            );
        }

        // Copiar campos de transformación
        newHeader.setSourceField(sourceHeader.getSourceField());
        newHeader.setRegexPattern(sourceHeader.getRegexPattern());

        // Guardar la cabecera
        HeaderConfiguration savedHeader = headerConfigurationRepository.save(newHeader);

        // Copiar aliases
        int aliasesCopied = 0;
        if (sourceHeader.getAliases() != null && !sourceHeader.getAliases().isEmpty()) {
            for (var sourceAlias : sourceHeader.getAliases()) {
                savedHeader.addAlias(sourceAlias.getAlias(), sourceAlias.isPrincipal());
                aliasesCopied++;
            }
            // Guardar con aliases
            headerConfigurationRepository.save(savedHeader);
        }

        return aliasesCopied;
    }
}
