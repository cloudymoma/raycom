package bindiego;

import static org.junit.Assert.*;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.google.api.services.bigquery.model.TableDataInsertAllResponse;
import com.google.api.services.bigquery.model.TableFieldSchema;
import com.google.api.services.bigquery.model.TableReference;
import com.google.api.services.bigquery.model.TableRow;
import com.google.api.services.bigquery.model.TableSchema;
import com.google.protobuf.Descriptors;
import com.google.protobuf.DynamicMessage;
import java.io.ByteArrayOutputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Paths;
import java.util.Arrays;
import java.util.Collections;
import java.util.List;
import java.util.Map;
import org.apache.beam.sdk.PipelineResult;
import org.apache.beam.sdk.coders.Coder;
import org.apache.beam.sdk.io.gcp.bigquery.BigQueryIO;
import org.apache.beam.sdk.io.gcp.bigquery.BigQueryInsertError;
import org.apache.beam.sdk.io.gcp.bigquery.BigQueryInsertErrorCoder;
import org.apache.beam.sdk.io.gcp.bigquery.BigQueryStorageApiInsertError;
import org.apache.beam.sdk.io.gcp.bigquery.BigQueryStorageApiInsertErrorCoder;
import org.apache.beam.sdk.io.gcp.bigquery.TableRowJsonCoder;
import org.apache.beam.sdk.io.gcp.bigquery.TableRowToStorageApiProto;
import org.apache.beam.sdk.io.gcp.bigquery.WriteResult;
import org.apache.beam.sdk.metrics.MetricNameFilter;
import org.apache.beam.sdk.metrics.MetricQueryResults;
import org.apache.beam.sdk.metrics.MetricResult;
import org.apache.beam.sdk.metrics.MetricsFilter;
import org.apache.beam.sdk.options.PipelineOptionsFactory;
import org.apache.beam.sdk.options.ValueProvider;
import org.apache.beam.sdk.testing.PAssert;
import org.apache.beam.sdk.testing.TestPipeline;
import org.apache.beam.sdk.testing.TestStream;
import org.apache.beam.sdk.transforms.Create;
import org.apache.beam.sdk.transforms.ParDo;
import org.apache.beam.sdk.values.PCollection;
import org.json.JSONObject;
import org.junit.Rule;
import org.junit.Test;
import org.junit.runner.RunWith;
import org.junit.runners.JUnit4;

/**
 * Unit tests for BigQuery JSON schema parsing and JSON column ingestion handling
 * in {@link BindiegoStreaming}.
 */
@RunWith(JUnit4.class)
public class BindiegoStreamingJsonTest {

    private static final ObjectMapper MAPPER = new ObjectMapper();

    @Rule
    public final transient TestPipeline pipeline = TestPipeline.create();

    private TableSchema loadSchemaFile(String relativePath) throws Exception {
        String raw = Files.readString(Paths.get(relativePath), StandardCharsets.UTF_8);
        return BindiegoStreaming.parseSchema(new JSONObject(raw));
    }

    private TableFieldSchema findField(TableSchema schema, String name) {
        for (TableFieldSchema field : schema.getFields()) {
            if (name.equals(field.getName())) {
                return field;
            }
        }
        return null;
    }

    @Test
    public void testParseSchemaWithDesc_includesNewJsonColumnsAndLegacyColumns() throws Exception {
        TableSchema schema = loadSchemaFile("schemas/bq_firebase_with_desc.json");

        // Legacy columns preserved for backwards compatibility
        TableFieldSchema eventParams = findField(schema, "event_params");
        assertNotNull(eventParams);
        assertEquals("RECORD", eventParams.getType());
        assertEquals("REPEATED", eventParams.getMode());
        assertNotNull(eventParams.getDescription());
        assertFalse(eventParams.getDescription().isEmpty());

        TableFieldSchema userPropsLegacy = findField(schema, "user_properties");
        assertNotNull(userPropsLegacy);
        assertEquals("RECORD", userPropsLegacy.getType());
        assertEquals("REPEATED", userPropsLegacy.getMode());

        TableFieldSchema device = findField(schema, "device");
        assertNotNull(device);
        assertEquals("RECORD", device.getType());
        assertEquals("NULLABLE", device.getMode());
        // Nested field description preserved
        TableFieldSchema deviceCategory = device.getFields().get(0);
        assertEquals("category", deviceCategory.getName());
        assertNotNull(deviceCategory.getDescription());
        assertFalse(deviceCategory.getDescription().isEmpty());

        // New native BigQuery JSON columns
        for (String col : Arrays.asList("event_props", "user_props", "device_props")) {
            TableFieldSchema field = findField(schema, col);
            assertNotNull("Expected JSON column " + col, field);
            assertEquals("JSON", field.getType());
            assertEquals("NULLABLE", field.getMode());
            assertNotNull("Expected description for " + col, field.getDescription());
            assertFalse(field.getDescription().isEmpty());
        }

        // Extracted JSON field specs match exactly the 3 new columns
        Map<String, BindiegoStreaming.JsonFieldSpec> specs =
            BindiegoStreaming.extractJsonFieldSpecs(schema);
        assertEquals(3, specs.size());
        assertTrue(specs.containsKey("event_props"));
        assertTrue(specs.containsKey("user_props"));
        assertTrue(specs.containsKey("device_props"));
    }

    @Test
    public void testParseLegacySchema_hasNoJsonColumns() throws Exception {
        TableSchema legacySchema = loadSchemaFile("schemas/bq_firebase.json");

        assertNull(findField(legacySchema, "event_props"));
        assertNull(findField(legacySchema, "user_props"));
        assertNull(findField(legacySchema, "device_props"));

        Map<String, BindiegoStreaming.JsonFieldSpec> specs =
            BindiegoStreaming.extractJsonFieldSpecs(legacySchema);
        assertTrue(specs.isEmpty());
    }

    @Test
    public void testResolveBqWriteMethod() {
        assertEquals(
            BigQueryIO.Write.Method.FILE_LOADS,
            BindiegoStreaming.resolveBqWriteMethod("fileloads"));
        assertEquals(
            BigQueryIO.Write.Method.FILE_LOADS,
            BindiegoStreaming.resolveBqWriteMethod("file-loads"));
        assertEquals(
            BigQueryIO.Write.Method.FILE_LOADS,
            BindiegoStreaming.resolveBqWriteMethod("file_loads"));
        assertEquals(
            BigQueryIO.Write.Method.FILE_LOADS,
            BindiegoStreaming.resolveBqWriteMethod(" FILELOADS "));
        assertEquals(
            BigQueryIO.Write.Method.STREAMING_INSERTS,
            BindiegoStreaming.resolveBqWriteMethod("streaming"));
        assertEquals(
            BigQueryIO.Write.Method.STREAMING_INSERTS,
            BindiegoStreaming.resolveBqWriteMethod("streaming-inserts"));
        assertEquals(
            BigQueryIO.Write.Method.STREAMING_INSERTS,
            BindiegoStreaming.resolveBqWriteMethod("streaming_inserts"));
        assertEquals(
            BigQueryIO.Write.Method.STREAMING_INSERTS,
            BindiegoStreaming.resolveBqWriteMethod(null));
        assertEquals(
            BigQueryIO.Write.Method.STREAMING_INSERTS,
            BindiegoStreaming.resolveBqWriteMethod("  "));
        assertEquals(
            BigQueryIO.Write.Method.STORAGE_WRITE_API,
            BindiegoStreaming.resolveBqWriteMethod("storage-write-api"));
        assertEquals(
            BigQueryIO.Write.Method.STORAGE_WRITE_API,
            BindiegoStreaming.resolveBqWriteMethod("storage_write_api"));
        assertEquals(
            BigQueryIO.Write.Method.STORAGE_WRITE_API,
            BindiegoStreaming.resolveBqWriteMethod("storagewriteapi"));
        assertEquals(
            BigQueryIO.Write.Method.STORAGE_API_AT_LEAST_ONCE,
            BindiegoStreaming.resolveBqWriteMethod("storage-api-at-least-once"));
        assertEquals(
            BigQueryIO.Write.Method.STORAGE_API_AT_LEAST_ONCE,
            BindiegoStreaming.resolveBqWriteMethod("storage_api_at_least_once"));
        assertEquals(
            BigQueryIO.Write.Method.STORAGE_API_AT_LEAST_ONCE,
            BindiegoStreaming.resolveBqWriteMethod("storageapiatleastonce"));
    }

    @Test
    public void testResolveBqWriteMethod_rejectsUnknownValue() {
        IllegalArgumentException ex = assertThrows(
            IllegalArgumentException.class,
            () -> BindiegoStreaming.resolveBqWriteMethod("storage-write-ap"));
        assertTrue(ex.getMessage().contains("Unsupported bqWriteMethod"));
    }

    private BindiegoStreamingOptions createBasicWriteOptions(Integer triggerSec) {
        BindiegoStreamingOptions options =
            PipelineOptionsFactory.as(BindiegoStreamingOptions.class);
        options.setStreaming(true);
        options.setBqOutputTable(ValueProvider.StaticValueProvider.of("proj:ds.tbl"));
        options.setGcsTempLocation(ValueProvider.StaticValueProvider.of("gs://bucket/tmp/"));
        options.setStorageWriteApiTriggeringFrequencySec(triggerSec);
        return options;
    }

    private WriteResult expandBasicWrite(BigQueryIO.Write.Method method) throws Exception {
        TableSchema schema = loadSchemaFile("schemas/bq_firebase_with_desc.json");
        BindiegoStreamingOptions options = createBasicWriteOptions(30);
        TestPipeline p = TestPipeline.fromOptions(options);
        PCollection<TableRow> unboundedRows = p.apply(
            "UnboundedInput-" + method.name(),
            TestStream.create(TableRowJsonCoder.of()).advanceWatermarkToInfinity());
        return BindiegoStreaming.writeBasicModeToBigQuery(unboundedRows, schema, method, options);
    }

    @Test
    public void testWriteBasicModeToBigQuery_fileLoads() throws Exception {
        assertNotNull(expandBasicWrite(BigQueryIO.Write.Method.FILE_LOADS));
    }

    @Test
    public void testWriteBasicModeToBigQuery_streamingInserts() throws Exception {
        WriteResult result = expandBasicWrite(BigQueryIO.Write.Method.STREAMING_INSERTS);
        assertNotNull(result.getFailedInsertsWithErr());
    }

    @Test
    public void testWriteBasicModeToBigQuery_storageWriteApi() throws Exception {
        WriteResult result = expandBasicWrite(BigQueryIO.Write.Method.STORAGE_WRITE_API);
        assertNotNull(result.getFailedStorageApiInserts());
    }

    @Test
    public void testWriteBasicModeToBigQuery_storageApiAtLeastOnce() throws Exception {
        WriteResult result = expandBasicWrite(BigQueryIO.Write.Method.STORAGE_API_AT_LEAST_ONCE);
        assertNotNull(result.getFailedStorageApiInserts());
    }

    @Test
    public void testBuildBasicModeBigQueryWrite_defaultsNullTriggeringFrequencyTo60s()
            throws Exception {
        assertEquals(60L, BindiegoStreaming.resolveStorageWriteApiTriggeringFrequencySec(null));
        TableSchema schema = loadSchemaFile("schemas/bq_firebase_with_desc.json");
        BindiegoStreamingOptions options = createBasicWriteOptions(null);
        TestPipeline p = TestPipeline.fromOptions(options);
        PCollection<TableRow> unboundedRows = p.apply(
            TestStream.create(TableRowJsonCoder.of()).advanceWatermarkToInfinity());
        assertNotNull(BindiegoStreaming.writeBasicModeToBigQuery(
            unboundedRows, schema, BigQueryIO.Write.Method.STORAGE_WRITE_API, options));
    }

    @Test
    public void testBuildBasicModeBigQueryWrite_rejectsZeroTriggeringFrequency() throws Exception {
        TableSchema schema = loadSchemaFile("schemas/bq_firebase_with_desc.json");
        BindiegoStreamingOptions options = createBasicWriteOptions(0);
        IllegalArgumentException ex = assertThrows(
            IllegalArgumentException.class,
            () -> BindiegoStreaming.buildBasicModeBigQueryWrite(
                schema, BigQueryIO.Write.Method.STORAGE_WRITE_API, options));
        assertTrue(ex.getMessage().contains("storageWriteApiTriggeringFrequencySec must be > 0"));
    }

    @Test
    public void testBuildBasicModeBigQueryWrite_rejectsNegativeTriggeringFrequency()
            throws Exception {
        TableSchema schema = loadSchemaFile("schemas/bq_firebase_with_desc.json");
        BindiegoStreamingOptions options = createBasicWriteOptions(-5);
        IllegalArgumentException ex = assertThrows(
            IllegalArgumentException.class,
            () -> BindiegoStreaming.buildBasicModeBigQueryWrite(
                schema, BigQueryIO.Write.Method.STORAGE_WRITE_API, options));
        assertTrue(ex.getMessage().contains("storageWriteApiTriggeringFrequencySec must be > 0"));
    }

    @Test
    public void testMain_propagatesInvalidBqWriteMethodInsteadOfExitingZero() {
        IllegalArgumentException ex = assertThrows(
            IllegalArgumentException.class,
            () -> BindiegoStreaming.main(
                "--project=test-project",
                "--region=us-central1",
                "--isBasic=true",
                "--bqWriteMethod=storage-write-ap",
                "--subscription=projects/test-project/subscriptions/s",
                "--outputDir=gs://b/out/",
                "--errOutputDir=gs://b/err/",
                "--bqSchema=gs://b/schema.json",
                "--bqOutputTable=test-project:ds.tbl",
                "--gcsTempLocation=gs://b/tmp/",
                "--avroSchema=gs://b/schema.avsc",
                "--btInstanceId=bt",
                "--btTableIdTall=tall",
                "--btTableIdWide=wide",
                "--jdbcClass=com.mysql.cj.jdbc.Driver",
                "--jdbcConn=jdbc:mysql://localhost/db",
                "--jdbcUsername=u",
                "--jdbcPassword=p",
                "--esHost=http://localhost:9200",
                "--esUser=u",
                "--esPass=p",
                "--esIndex=idx"));
        assertTrue(
            "Expected failure from resolveBqWriteMethod inside run(), got: " + ex.getMessage(),
            ex.getMessage() != null && ex.getMessage().contains("Unsupported bqWriteMethod"));
    }

    @Test
    public void testFileLoads_preservesInlineJsonObjectsAndUnwrapsPreStringifiedObjects()
            throws Exception {
        TableSchema schema = loadSchemaFile("schemas/bq_firebase_with_desc.json");
        Map<String, BindiegoStreaming.JsonFieldSpec> specs =
            BindiegoStreaming.extractJsonFieldSpecs(schema);

        BindiegoStreaming.DecodeFirebaseJsonToTableRow fn =
            new BindiegoStreaming.DecodeFirebaseJsonToTableRow(
                specs, BigQueryIO.Write.Method.FILE_LOADS);

        String payload = "{"
            + "\"event_date\":\"20261208\","
            + "\"event_timestamp\":1700000000123456,"
            + "\"event_name\":\"purchase\","
            + "\"perf_ts\":999,"
            + "\"event_props\":{\"campaign\":\"winter\",\"level\":5,\"vip\":true,\"tags\":[\"a\",\"b\"]},"
            + "\"user_props\":\"{\\\"tier\\\":\\\"gold\\\",\\\"score\\\":99}\","
            + "\"device_props\":null"
            + "}";

        TableRow row = fn.decodeAndNormalize(payload);
        assertFalse(row.containsKey("perf_ts"));
        assertEquals(1700000000L, row.get("event_ts"));
        assertTrue(row.get("event_props") instanceof Map);
        assertTrue(row.get("user_props") instanceof Map);
        assertNull(row.get("device_props"));

        // Verify actual NDJSON written by Beam's TableRowJsonCoder for FILE_LOADS
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        TableRowJsonCoder.of().encode(row, out, Coder.Context.OUTER);
        JsonNode ndjson = MAPPER.readTree(out.toString(StandardCharsets.UTF_8));

        assertTrue(ndjson.get("event_props").isObject());
        assertEquals("winter", ndjson.get("event_props").get("campaign").asText());
        assertEquals(5, ndjson.get("event_props").get("level").asInt());
        assertTrue(ndjson.get("event_props").get("vip").asBoolean());

        // Pre-stringified JSON object was unwrapped so NDJSON load stores a JSON object, not a string
        assertTrue(ndjson.get("user_props").isObject());
        assertEquals("gold", ndjson.get("user_props").get("tier").asText());
        assertEquals(99, ndjson.get("user_props").get("score").asInt());
    }

    @Test
    public void testStreamingInserts_stringifiesJsonColumnsWithoutDoubleEncoding()
            throws Exception {
        TableSchema schema = loadSchemaFile("schemas/bq_firebase_with_desc.json");
        Map<String, BindiegoStreaming.JsonFieldSpec> specs =
            BindiegoStreaming.extractJsonFieldSpecs(schema);

        BindiegoStreaming.DecodeFirebaseJsonToTableRow fn =
            new BindiegoStreaming.DecodeFirebaseJsonToTableRow(
                specs, BigQueryIO.Write.Method.STREAMING_INSERTS);

        String payload = "{"
            + "\"event_date\":\"20261208\","
            + "\"event_timestamp\":1700000000123456,"
            + "\"event_name\":\"purchase\","
            + "\"event_props\":{\"campaign\":\"winter\",\"level\":5,\"vip\":true},"
            + "\"user_props\":\"{\\\"tier\\\":\\\"gold\\\"}\","
            + "\"device_props\":\"plain_label\""
            + "}";

        TableRow row = fn.decodeAndNormalize(payload);
        assertEquals(1700000000L, row.get("event_ts"));

        // STREAMING_INSERTS requires JSON columns to be valid JSON strings
        assertTrue(row.get("event_props") instanceof String);
        JsonNode eventProps = MAPPER.readTree((String) row.get("event_props"));
        assertTrue(eventProps.isObject());
        assertEquals("winter", eventProps.get("campaign").asText());
        assertEquals(5, eventProps.get("level").asInt());
        assertTrue(eventProps.get("vip").asBoolean());

        // Pre-stringified JSON object must NOT be double-encoded
        assertTrue(row.get("user_props") instanceof String);
        JsonNode userProps = MAPPER.readTree((String) row.get("user_props"));
        assertTrue(userProps.isObject());
        assertEquals("gold", userProps.get("tier").asText());

        // Plain string scalar becomes a valid JSON string literal ("\"plain_label\"")
        assertEquals("\"plain_label\"", row.get("device_props"));
    }

    @Test
    public void testStorageWriteApi_convertsToValidProtoDynamicMessage() throws Exception {
        TableSchema schema = loadSchemaFile("schemas/bq_firebase_with_desc.json");
        Map<String, BindiegoStreaming.JsonFieldSpec> specs =
            BindiegoStreaming.extractJsonFieldSpecs(schema);

        BindiegoStreaming.DecodeFirebaseJsonToTableRow fn =
            new BindiegoStreaming.DecodeFirebaseJsonToTableRow(
                specs, BigQueryIO.Write.Method.STORAGE_WRITE_API);

        String payload = "{"
            + "\"event_date\":\"20261208\","
            + "\"event_timestamp\":1700000000123456,"
            + "\"event_name\":\"app_open\","
            + "\"user_pseudo_id\":\"u-123\","
            + "\"event_props\":{\"screen\":\"home\",\"count\":3},"
            + "\"user_props\":{\"vip\":true},"
            + "\"device_props\":{\"screen_w\":1170,\"screen_h\":2532,\"network\":\"5g\"}"
            + "}";

        TableRow row = fn.decodeAndNormalize(payload);

        // Run through Beam's real Storage Write API proto converter
        com.google.cloud.bigquery.storage.v1.TableSchema protoSchema =
            TableRowToStorageApiProto.schemaToProtoTableSchema(schema);
        TableRowToStorageApiProto.SchemaInformation schemaInfo =
            TableRowToStorageApiProto.SchemaInformation.fromTableSchema(protoSchema);
        Descriptors.Descriptor descriptor =
            TableRowToStorageApiProto.getDescriptorFromTableSchema(protoSchema, true, false);

        DynamicMessage msg =
            TableRowToStorageApiProto.messageFromTableRow(
                schemaInfo,
                descriptor,
                row,
                false,
                false,
                null,
                null,
                (String) null,
                TableRowToStorageApiProto.ErrorCollector.DONT_COLLECT);

        // Verify timestamp is whole-second epoch micros (1700000000 * 1_000_000)
        assertEquals(
            1700000000000000L,
            msg.getField(descriptor.findFieldByName("event_ts")));

        // Verify JSON columns in proto are valid JSON strings (not Java Map.toString())
        String eventPropsJson =
            (String) msg.getField(descriptor.findFieldByName("event_props"));
        JsonNode eventPropsNode = MAPPER.readTree(eventPropsJson);
        assertEquals("home", eventPropsNode.get("screen").asText());
        assertEquals(3, eventPropsNode.get("count").asInt());

        String devicePropsJson =
            (String) msg.getField(descriptor.findFieldByName("device_props"));
        JsonNode devicePropsNode = MAPPER.readTree(devicePropsJson);
        assertEquals(1170, devicePropsNode.get("screen_w").asInt());
        assertEquals("5g", devicePropsNode.get("network").asText());
    }

    @Test
    public void testStorageWriteApi_normalizesDirectEventTsWithoutEventTimestamp() throws Exception {
        TableSchema schema = loadSchemaFile("schemas/bq_firebase_with_desc.json");
        Map<String, BindiegoStreaming.JsonFieldSpec> specs =
            BindiegoStreaming.extractJsonFieldSpecs(schema);

        BindiegoStreaming.DecodeFirebaseJsonToTableRow fn =
            new BindiegoStreaming.DecodeFirebaseJsonToTableRow(
                specs, BigQueryIO.Write.Method.STORAGE_WRITE_API);

        com.google.cloud.bigquery.storage.v1.TableSchema protoSchema =
            TableRowToStorageApiProto.schemaToProtoTableSchema(schema);
        TableRowToStorageApiProto.SchemaInformation schemaInfo =
            TableRowToStorageApiProto.SchemaInformation.fromTableSchema(protoSchema);
        Descriptors.Descriptor descriptor =
            TableRowToStorageApiProto.getDescriptorFromTableSchema(protoSchema, true, false);

        // Epoch seconds without event_timestamp -> scaled to micros (not interpreted as 1970)
        TableRow secRow = fn.decodeAndNormalize(
            "{\"event_ts\":1700000000,\"event_name\":\"ping\"}");
        DynamicMessage secMsg = TableRowToStorageApiProto.messageFromTableRow(
            schemaInfo, descriptor, secRow, false, false, null, null, (String) null,
            TableRowToStorageApiProto.ErrorCollector.DONT_COLLECT);
        assertEquals(1700000000000000L, secMsg.getField(descriptor.findFieldByName("event_ts")));

        // Already epoch micros -> not double-multiplied
        TableRow microRow = fn.decodeAndNormalize(
            "{\"event_ts\":1700000000000000,\"event_name\":\"ping\"}");
        DynamicMessage microMsg = TableRowToStorageApiProto.messageFromTableRow(
            schemaInfo, descriptor, microRow, false, false, null, null, (String) null,
            TableRowToStorageApiProto.ErrorCollector.DONT_COLLECT);
        assertEquals(1700000000000000L, microMsg.getField(descriptor.findFieldByName("event_ts")));

        // ISO-8601 string -> preserved and parsed by Beam's converter
        TableRow isoRow = fn.decodeAndNormalize(
            "{\"event_ts\":\"2023-11-14T22:13:20Z\",\"event_name\":\"ping\"}");
        DynamicMessage isoMsg = TableRowToStorageApiProto.messageFromTableRow(
            schemaInfo, descriptor, isoRow, false, false, null, null, (String) null,
            TableRowToStorageApiProto.ErrorCollector.DONT_COLLECT);
        assertEquals(1700000000000000L, isoMsg.getField(descriptor.findFieldByName("event_ts")));
    }

    @Test
    public void testBackwardsCompatibility_legacyPayloadWithoutJsonColumns() throws Exception {
        TableSchema schema = loadSchemaFile("schemas/bq_firebase_with_desc.json");
        Map<String, BindiegoStreaming.JsonFieldSpec> specs =
            BindiegoStreaming.extractJsonFieldSpecs(schema);

        BindiegoStreaming.DecodeFirebaseJsonToTableRow fn =
            new BindiegoStreaming.DecodeFirebaseJsonToTableRow(
                specs, BigQueryIO.Write.Method.STREAMING_INSERTS);

        String legacyPayload = "{"
            + "\"event_date\":\"20261208\","
            + "\"event_timestamp\":1700000000000000,"
            + "\"event_name\":\"screen_view\","
            + "\"event_params\":[{\"key\":\"page\",\"value\":{\"string_value\":\"/home\"}}],"
            + "\"device\":{\"category\":\"mobile\",\"operating_system\":\"iOS\"}"
            + "}";

        TableRow row = fn.decodeAndNormalize(legacyPayload);
        assertEquals("screen_view", row.get("event_name"));
        assertEquals(1700000000L, row.get("event_ts"));
        assertTrue(row.get("event_params") instanceof List);
        assertTrue(row.get("device") instanceof Map);
        assertFalse(row.containsKey("event_props"));
        assertFalse(row.containsKey("user_props"));
        assertFalse(row.containsKey("device_props"));
    }

    @Test
    public void testTrailingGarbageInJsonStringNotMisparsed() throws Exception {
        TableSchema schema = loadSchemaFile("schemas/bq_firebase_with_desc.json");
        Map<String, BindiegoStreaming.JsonFieldSpec> specs =
            BindiegoStreaming.extractJsonFieldSpecs(schema);

        BindiegoStreaming.DecodeFirebaseJsonToTableRow fileLoadsFn =
            new BindiegoStreaming.DecodeFirebaseJsonToTableRow(
                specs, BigQueryIO.Write.Method.FILE_LOADS);
        BindiegoStreaming.DecodeFirebaseJsonToTableRow streamingFn =
            new BindiegoStreaming.DecodeFirebaseJsonToTableRow(
                specs, BigQueryIO.Write.Method.STREAMING_INSERTS);

        String payload = "{"
            + "\"event_timestamp\":1700000000000000,"
            + "\"event_props\":\"{\\\"a\\\":1} trailing\","
            + "\"user_props\":\"{\\\"a\\\":1} {\\\"b\\\":2}\""
            + "}";

        TableRow fileRow = fileLoadsFn.decodeAndNormalize(payload);
        assertEquals("{\"a\":1} trailing", fileRow.get("event_props"));
        assertEquals("{\"a\":1} {\"b\":2}", fileRow.get("user_props"));

        TableRow streamRow = streamingFn.decodeAndNormalize(payload);
        assertEquals("\"{\\\"a\\\":1} trailing\"", streamRow.get("event_props"));
        assertEquals("\"{\\\"a\\\":1} {\\\"b\\\":2}\"", streamRow.get("user_props"));
    }

    @Test
    public void testNestedAndRepeatedJsonFields_normalizedRecursively() throws Exception {
        TableSchema customSchema = new TableSchema().setFields(Arrays.asList(
            new TableFieldSchema().setName("event_timestamp").setType("INTEGER").setMode("NULLABLE"),
            new TableFieldSchema().setName("event_ts").setType("TIMESTAMP").setMode("NULLABLE"),
            new TableFieldSchema().setName("tags_json").setType("JSON").setMode("REPEATED"),
            new TableFieldSchema()
                .setName("wrapper")
                .setType("RECORD")
                .setMode("NULLABLE")
                .setFields(Collections.singletonList(
                    new TableFieldSchema().setName("meta").setType("JSON").setMode("NULLABLE")
                ))
        ));

        Map<String, BindiegoStreaming.JsonFieldSpec> specs =
            BindiegoStreaming.extractJsonFieldSpecs(customSchema);
        assertEquals(2, specs.size());

        BindiegoStreaming.DecodeFirebaseJsonToTableRow fn =
            new BindiegoStreaming.DecodeFirebaseJsonToTableRow(
                specs, BigQueryIO.Write.Method.STREAMING_INSERTS);

        String payload = "{"
            + "\"event_timestamp\":1700000000000000,"
            + "\"tags_json\":[{\"k\":1},{\"k\":2}],"
            + "\"wrapper\":{\"meta\":{\"nested\":true}}"
            + "}";

        TableRow row = fn.decodeAndNormalize(payload);
        @SuppressWarnings("unchecked")
        List<Object> tags = (List<Object>) row.get("tags_json");
        assertEquals(2, tags.size());
        assertEquals("{\"k\":1}", tags.get(0));
        assertEquals("{\"k\":2}", tags.get(1));

        @SuppressWarnings("unchecked")
        Map<String, Object> wrapper = (Map<String, Object>) row.get("wrapper");
        assertEquals("{\"nested\":true}", wrapper.get("meta"));
    }

    @Test
    public void testDecodeDoFn_runsThroughBeamPipelineAndSkipsMalformedJson() throws Exception {
        TableSchema schema = loadSchemaFile("schemas/bq_firebase_with_desc.json");
        Map<String, BindiegoStreaming.JsonFieldSpec> specs =
            BindiegoStreaming.extractJsonFieldSpecs(schema);

        String validPayload = "{"
            + "\"event_timestamp\":1700000000000000,"
            + "\"event_name\":\"click\","
            + "\"event_props\":{\"btn\":\"buy\"}"
            + "}";
        String malformedPayload = "{not-valid-json";
        String jsonNullPayload = "null";
        String blankPayload = "   ";
        String concatenatedPayload = "{\"event_name\":\"a\"}{\"event_name\":\"b\"}";

        PCollection<TableRow> rows = pipeline
            .apply(Create.of(
                validPayload,
                malformedPayload,
                jsonNullPayload,
                blankPayload,
                concatenatedPayload))
            .apply(ParDo.of(new BindiegoStreaming.DecodeFirebaseJsonToTableRow(
                specs, BigQueryIO.Write.Method.STREAMING_INSERTS)));

        PAssert.that(rows).satisfies(iterable -> {
            int count = 0;
            for (TableRow row : iterable) {
                count++;
                assertEquals("click", row.get("event_name"));
                assertEquals(1700000000L, ((Number) row.get("event_ts")).longValue());
                assertEquals("{\"btn\":\"buy\"}", row.get("event_props"));
            }
            assertEquals("Malformed/null/blank/concatenated JSON should not emit rows", 1, count);
            return null;
        });

        PipelineResult result = pipeline.run();
        result.waitUntilFinish();

        MetricQueryResults metrics = result.metrics().queryMetrics(
            MetricsFilter.builder()
                .addNameFilter(MetricNameFilter.named(
                    BindiegoStreaming.DecodeFirebaseJsonToTableRow.class, "decode_errors"))
                .build());
        long decodeErrors = 0;
        for (MetricResult<Long> counter : metrics.getCounters()) {
            decodeErrors += counter.getAttempted();
        }
        assertEquals(4L, decodeErrors);
    }

    @Test
    public void testLogFailedInserts_countsStorageApiAndStreamingFailures() {
        BigQueryStorageApiInsertError storageErr = new BigQueryStorageApiInsertError(
            new TableRow().set("event_name", "bad_storage"), "invalid json");
        BigQueryInsertError streamingErr = new BigQueryInsertError(
            new TableRow().set("event_name", "bad_streaming"),
            new TableDataInsertAllResponse.InsertErrors(),
            new TableReference().setProjectId("test-project").setDatasetId("ds").setTableId("tbl"));

        pipeline
            .apply(
                "StorageErrors",
                Create.of(storageErr).withCoder(BigQueryStorageApiInsertErrorCoder.of()))
            .apply(ParDo.of(new BindiegoStreaming.LogFailedStorageApiInserts()));
        pipeline
            .apply(
                "StreamingErrors",
                Create.of(streamingErr).withCoder(BigQueryInsertErrorCoder.of()))
            .apply(ParDo.of(new BindiegoStreaming.LogFailedStreamingInserts()));

        PipelineResult result = pipeline.run();
        result.waitUntilFinish();

        MetricQueryResults storageMetrics = result.metrics().queryMetrics(
            MetricsFilter.builder()
                .addNameFilter(MetricNameFilter.named(
                    BindiegoStreaming.LogFailedStorageApiInserts.class,
                    "bq_storage_api_failed_inserts"))
                .build());
        long storageFailures = 0;
        for (MetricResult<Long> counter : storageMetrics.getCounters()) {
            storageFailures += counter.getAttempted();
        }
        assertEquals(1L, storageFailures);

        MetricQueryResults streamingMetrics = result.metrics().queryMetrics(
            MetricsFilter.builder()
                .addNameFilter(MetricNameFilter.named(
                    BindiegoStreaming.LogFailedStreamingInserts.class,
                    "bq_streaming_failed_inserts"))
                .build());
        long streamingFailures = 0;
        for (MetricResult<Long> counter : streamingMetrics.getCounters()) {
            streamingFailures += counter.getAttempted();
        }
        assertEquals(1L, streamingFailures);
    }

    @Test
    public void testFormatFailedRowSummary_excludesPiiFields() {
        TableRow row = new TableRow()
            .set("event_name", "purchase")
            .set("event_timestamp", 1700000000123456L)
            .set("event_ts", 1700000000L)
            .set("user_id", "secret-user-42")
            .set("user_props", "{\"email\":\"a@b.com\"}");

        String summary = BindiegoStreaming.formatFailedRowSummary(row);
        assertTrue(summary.contains("event_name=purchase"));
        assertTrue(summary.contains("event_timestamp=1700000000123456"));
        assertTrue(summary.contains("event_ts=1700000000"));
        assertFalse(summary.contains("secret-user-42"));
        assertFalse(summary.contains("a@b.com"));

        assertEquals(
            "event_name=null, event_timestamp=null, event_ts=null",
            BindiegoStreaming.formatFailedRowSummary(null));
    }
}
