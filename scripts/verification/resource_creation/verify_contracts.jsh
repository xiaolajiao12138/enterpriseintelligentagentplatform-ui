import com.fasterxml.jackson.databind.*;
import com.fasterxml.jackson.databind.node.*;
import com.networknt.schema.*;
import com.networknt.schema.dialect.Dialects;
import java.nio.file.*;
import java.security.*;
import java.util.*;

var root = Path.of(System.getProperty("user.dir"));
var protocol = root.resolve("server/src/main/resources/protocol/resource-creation");
var json = new ObjectMapper();
var sources = json.readTree(Files.readString(protocol.resolve("sources.lock.json")));
int checks = 0;
for (var source : sources.path("sources")) {
    var bytes = Files.readAllBytes(protocol.resolve(source.path("localPath").asText()));
    var actual = HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(bytes));
    if (!actual.equals(source.path("sha256").asText())) { System.err.println("SOURCE_HASH_FAILED " + source); System.exit(1); }
    checks++;
}
Schema compile(JsonNode document) {
    return SchemaRegistry.withDefaultDialect(Dialects.getDraft202012()).getSchema(document);
}
var eventDocument = json.readTree(Files.readString(protocol.resolve("ag-ui/schema.json")));
var inputDocument = eventDocument.deepCopy();
((ObjectNode) inputDocument).put("$ref", "#/$defs/RunAgentInput");
((ObjectNode) inputDocument).remove("$id");
var schemas = Map.of("event", compile(eventDocument), "input", compile(inputDocument), "a2ui", compile(json.readTree(Files.readString(protocol.resolve("a2ui/server_to_client.json")))), "action", compile(json.readTree(Files.readString(protocol.resolve("a2ui/client_to_server.json")))), "catalog", compile(json.readTree(Files.readString(protocol.resolve("creation-catalog.schema.json")))));
var fixtures = json.readTree(Files.readString(root.resolve("evidence/resource-creation/dev-handoff-01/schema-fixtures.json")));
int failures = 0;
for (var fixture : fixtures) {
    var errors = schemas.get(fixture.path("schema").asText()).validate(fixture.path("value"));
    boolean valid = errors.isEmpty();
    if (valid != fixture.path("valid").asBoolean()) {
        System.err.println("SCHEMA_FAILED " + fixture.path("name").asText() + " errors=" + errors);
        failures++;
    }
    checks++;
}
if (failures > 0) { System.err.println("SCHEMA_FAILED failures=" + failures); System.exit(1); }
System.out.println("RESOURCE_CREATION_SCHEMA_PASSED checks=" + checks + " fixtures=" + fixtures.size() + " validator=networknt/2.0.0 agUi=1.0 a2ui=0.8 catalog=creation-catalog/1");
/exit
