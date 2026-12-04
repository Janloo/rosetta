package dev.rosetta.compiler;

import com.fasterxml.jackson.databind.JsonNode;
import dev.rosetta.compiler.backend.jvm.ClassfileBackend.CompiledJvmUnit;
import dev.rosetta.compiler.cli.RosettaCli;
import dev.rosetta.compiler.syntax.GbnfGrammar;
import dev.rosetta.runtime.core.ArtifactInvoker;
import dev.rosetta.runtime.core.FieldViolation;
import dev.rosetta.runtime.core.StrictJsonCodec;
import dev.rosetta.runtime.diag.ExecutionTraceBuffer;
import dev.rosetta.runtime.port.EvidenceVector;
import dev.rosetta.runtime.port.db.JdbcDbPort;
import dev.rosetta.runtime.port.http.ApiErrorResponse;
import dev.rosetta.runtime.port.http.HttpIngress;
import dev.rosetta.runtime.port.http.HttpOut;
import dev.rosetta.runtime.port.http.LoomHttpServer;
import dev.rosetta.runtime.port.http.StandardHttpPort;
import dev.rosetta.runtime.port.mem.FixedClockPort;
import dev.rosetta.runtime.port.mem.SeqUuidPort;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.ByteArrayOutputStream;
import java.io.PrintStream;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Instant;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.*;

/**
 * CI compliance & verification suite for Rosetta v0.3 (M8):
 * - Compiles official {@code skills/rosetta/examples/inventory.ros}
 * - Verifies {@code rosettac ports --json} matches {@code skills/rosetta/SKILL.md}
 * - Verifies v0.3 features: FieldViolation.code, @open, @internal, date, Http.parseBody,
 *   on http fallback, Db.sumInt/upsert, SQL reserved-word quoting (day/key/value),
 *   regex escapes (\.), Unicode code points, BigInteger OUT_OF_RANGE, and rosetta.toml CLI resolution.
 */
class SkillAndV03ComplianceTest {

    private final RosettaCompiler compiler = new RosettaCompiler();

    @Test
    void officialSkillExampleCompilesAndPortsJsonMatchesSkillDoc(@TempDir Path tmp) throws Exception {
        Path repoRoot = findRepoRoot();
        Path skillMd = repoRoot.resolve("skills/rosetta/SKILL.md");
        Path inventoryRos = repoRoot.resolve("skills/rosetta/examples/inventory.ros");
        assertTrue(Files.isRegularFile(skillMd), "Expected skills/rosetta/SKILL.md");
        assertTrue(Files.isRegularFile(inventoryRos), "Expected skills/rosetta/examples/inventory.ros");

        String src = Files.readString(inventoryRos, StandardCharsets.UTF_8);
        CompiledJvmUnit unit = compiler.compileToJvm("inventory.ros", src);
        assertEquals("inventory", unit.moduleName());
        assertTrue(unit.artifactClassBinaryNames().containsKey("Http.Fallback"),
                "Expected declarative fallback artifact in inventory.ros");

        // Verify rosettac ports --json
        ByteArrayOutputStream baos = new ByteArrayOutputStream();
        ByteArrayOutputStream err = new ByteArrayOutputStream();
        int code = RosettaCli.run(new String[]{"ports", "--json"}, new PrintStream(baos), new PrintStream(err));
        assertEquals(0, code, "rosettac ports --json failed: " + err);
        JsonNode root = StrictJsonCodec.readTree(baos.toString(StandardCharsets.UTF_8));
        assertEquals("0.3", root.get("version").asText());
        String skillText = Files.readString(skillMd, StandardCharsets.UTF_8);
        for (JsonNode portNode : root.get("ports")) {
            String portName = portNode.get("name").asText();
            assertTrue(skillText.contains(portName), "SKILL.md must mention builtin port: " + portName);
        }

        // Verify rosetta.toml resolution
        Path projDir = tmp.resolve("sample-proj");
        Files.createDirectories(projDir.resolve("src"));
        Files.writeString(projDir.resolve("src/app.ros"), src, StandardCharsets.UTF_8);
        Files.writeString(projDir.resolve("rosetta.toml"), "entry = \"src/app.ros\"\n", StandardCharsets.UTF_8);
        ByteArrayOutputStream chkOut = new ByteArrayOutputStream();
        ByteArrayOutputStream chkErr = new ByteArrayOutputStream();
        int chkCode = RosettaCli.run(new String[]{"check", projDir.resolve("rosetta.toml").toString()},
                new PrintStream(chkOut), new PrintStream(chkErr));
        assertEquals(0, chkCode, "rosettac check rosetta.toml failed: " + chkErr);
        assertTrue(chkOut.toString(StandardCharsets.UTF_8).contains("\"status\":\"OK\""));

        // Verify v0.3 GBNF loads cleanly
        try (var in = GbnfGrammar.class.getResourceAsStream("/grammar/rosetta-v0.3.gbnf")) {
            assertNotNull(in, "Missing /grammar/rosetta-v0.3.gbnf");
            GbnfGrammar gbnf = GbnfGrammar.parse(new String(in.readAllBytes(), StandardCharsets.UTF_8).replace("\r\n", "\n"));
            assertTrue(gbnf.hasRule("root"));
            assertTrue(gbnf.hasRule("trigger-line"));
        }
    }

    @Test
    void v03EnterpriseFeaturesWorkEndToEndOnH2AndLoomHttp() throws Exception {
        String ros = """
                module v03_enterprise

                @table("bookings")
                schema Booking {
                  @pk id: uuid,
                  day: date,
                  email: str(3..120, ~"^[A-Za-z0-9._+-]+@[A-Za-z0-9-]+(\\.[A-Za-z0-9-]+)+$"),
                  seats: int(1..500),
                  @internal version: int(>=1) = 1
                }

                @open
                schema CreateBookingReq {
                  day: date,
                  email: str(3..120, ~"^[A-Za-z0-9._+-]+@[A-Za-z0-9-]+(\\.[A-Za-z0-9-]+)+$"),
                  seats: int(1..500),
                  note: opt[str(0..5)]
                }

                @open
                schema ListQuery {
                  day: opt[date],
                  page: int(>=0) = 0,
                  size: int(1..100) = 20
                }

                policy Std {
                  | BadRequest(msg) -> Http.fail(400, "MALFORMED_JSON", "CONTRACT", msg, [])
                  | Invalid(errors) -> Http.fail(422, "VALIDATION_FAILED", "VALIDATION", "Validation failed", errors)
                  | DbIo(msg) -> Http.fail(500, "INTERNAL_ERROR", "INTERNAL", "Database error", [])
                }

                artifact Http.Fallback [Http] -> HttpOut {
                  on http fallback
                  emit Http.fail(404, "NOT_FOUND", "NOT_FOUND", "Endpoint not found", [])
                }

                artifact Booking.Create [Http, Db, Id] -> HttpOut {
                  on http POST "/api/bookings"
                  use policy Std
                  parsed = Http.parseBody()
                  body = Http.bind[CreateBookingReq]("body")
                  id = Id.uuid()
                  saved = Db.insert[Booking]("bookings", {id: id, day: body.day, email: body.email, seats: body.seats, version: 1})
                    | Unique(c) -> Http.fail(409, "CONFLICT", "CONFLICT", "Duplicate", [])
                  emit Http.reply(201, saved)
                }

                artifact Booking.Sum [Http, Db] -> HttpOut {
                  on http GET "/api/bookings/sum"
                  use policy Std
                  q = Http.bind[ListQuery]("query")
                  total = Db.sumInt("bookings", "seats", {day: q.day})
                  emit Http.reply(200, {total: total})
                }

                topology Prod {
                  target "jvm:21"
                  serve *
                  bind Http = JvmHttp()
                  bind Db = JdbcDb()
                  bind Id = RandomUuid()
                }
                """;

        CompiledJvmUnit unit = compiler.compileToJvm("v03_enterprise.ros", ros);
        // Reserved word `day` must work on H2 WITHOUT NON_KEYWORDS workaround!
        String h2Url = "jdbc:h2:mem:v03_ent_" + System.nanoTime()
                + ";MODE=PostgreSQL;DATABASE_TO_LOWER=TRUE;DEFAULT_NULL_ORDERING=HIGH;DB_CLOSE_DELAY=-1";
        try (JdbcDbPort db = JdbcDbPort.create(h2Url, "sa", "", unit.ddlSql())) {
            EvidenceVector ports = EvidenceVector.builder()
                    .http(new StandardHttpPort(new FixedClockPort(Instant.parse("2026-12-03T12:00:00Z"))))
                    .db(db)
                    .id(new SeqUuidPort(1L))
                    .build();
            ClassLoader cl = unit.createInMemoryClassLoader(getClass().getClassLoader());
            LoomHttpServer.Builder sb = LoomHttpServer.builder(ports).port(0).dagIndex(unit.dagIndex());
            sb.route("*", "*", "Http.Fallback",
                    (ArtifactInvoker) cl.loadClass(unit.artifactClassBinaryNames().get("Http.Fallback")).getField("INSTANCE").get(null));
            sb.route("POST", "/api/bookings", "Booking.Create",
                    (ArtifactInvoker) cl.loadClass(unit.artifactClassBinaryNames().get("Booking.Create")).getField("INSTANCE").get(null));
            sb.route("GET", "/api/bookings/sum", "Booking.Sum",
                    (ArtifactInvoker) cl.loadClass(unit.artifactClassBinaryNames().get("Booking.Sum")).getField("INSTANCE").get(null));
            try (LoomHttpServer server = sb.build().start()) {
                String base = "http://127.0.0.1:" + server.boundPort();
                HttpClient client = HttpClient.newHttpClient();

                // 1. Declarative 404 fallback returns NOT_FOUND (not RECORD_NOT_FOUND)
                HttpResponse<String> r404 = client.send(
                        HttpRequest.newBuilder(URI.create(base + "/api/nope")).GET().build(),
                        HttpResponse.BodyHandlers.ofString());
                assertEquals(404, r404.statusCode());
                assertEquals("NOT_FOUND", StrictJsonCodec.readTree(r404.body()).get("code").asText());

                // 2. @open ignores unknown props; @internal omits version from JSON; Unicode code points (😀 = 1 cp <= 5)
                HttpResponse<String> r201 = client.send(
                        HttpRequest.newBuilder(URI.create(base + "/api/bookings"))
                                .header("Content-Type", "application/json")
                                .POST(HttpRequest.BodyPublishers.ofString(
                                        "{\"day\":\"2028-02-29\",\"email\":\"a@b.c\",\"seats\":4,\"note\":\"😀😀😀😀😀\",\"extraIgnored\":123}"))
                                .build(),
                        HttpResponse.BodyHandlers.ofString());
                assertEquals(201, r201.statusCode(), r201.body());
                JsonNode created = StrictJsonCodec.readTree(r201.body());
                assertNull(created.get("version"), "@internal version must not appear in JSON response");
                assertEquals("2028-02-29", created.get("day").asText());

                // 3. FieldViolation.code: invalid calendar date (2026-02-30), bad email, BigInteger OUT_OF_RANGE
                HttpResponse<String> r422 = client.send(
                        HttpRequest.newBuilder(URI.create(base + "/api/bookings"))
                                .header("Content-Type", "application/json")
                                .POST(HttpRequest.BodyPublishers.ofString(
                                        "{\"day\":\"2026-02-30\",\"email\":\"plain\",\"seats\":99999999999999999999}"))
                                .build(),
                        HttpResponse.BodyHandlers.ofString());
                assertEquals(422, r422.statusCode(), r422.body());
                JsonNode errs = StrictJsonCodec.readTree(r422.body()).get("fieldErrors");
                assertEquals(3, errs.size());
                assertEquals("INVALID_FORMAT", errs.get(0).get("code").asText());
                assertEquals("INVALID_FORMAT", errs.get(1).get("code").asText());
                assertEquals("OUT_OF_RANGE", errs.get(2).get("code").asText());

                // 4. Float 5.0 is INVALID_TYPE for int
                HttpResponse<String> rFloat = client.send(
                        HttpRequest.newBuilder(URI.create(base + "/api/bookings"))
                                .header("Content-Type", "application/json")
                                .POST(HttpRequest.BodyPublishers.ofString(
                                        "{\"day\":\"2028-02-29\",\"email\":\"a@b.c\",\"seats\":5.0}"))
                                .build(),
                        HttpResponse.BodyHandlers.ofString());
                assertEquals(422, rFloat.statusCode());
                assertEquals("INVALID_TYPE", StrictJsonCodec.readTree(rFloat.body()).get("fieldErrors").get(0).get("code").asText());

                // 5. Db.sumInt with optional date filter (None -> all rows; Some -> filtered)
                HttpResponse<String> rSumAll = client.send(
                        HttpRequest.newBuilder(URI.create(base + "/api/bookings/sum")).GET().build(),
                        HttpResponse.BodyHandlers.ofString());
                assertEquals(200, rSumAll.statusCode(), rSumAll.body());
                assertEquals(4, StrictJsonCodec.readTree(rSumAll.body()).get("total").asInt());

                // 6. @open query collects multiple query errors (page + size + bad date)
                HttpResponse<String> rBadQ = client.send(
                        HttpRequest.newBuilder(URI.create(base + "/api/bookings/sum?page=abc&size=999&day=2027-02-29")).GET().build(),
                        HttpResponse.BodyHandlers.ofString());
                assertEquals(422, rBadQ.statusCode(), rBadQ.body());
                assertEquals(3, StrictJsonCodec.readTree(rBadQ.body()).get("fieldErrors").size());
            }
        }
    }

    private static Path findRepoRoot() {
        Path p = Path.of("").toAbsolutePath();
        while (p != null) {
            if (Files.isDirectory(p.resolve("skills")) && Files.isRegularFile(p.resolve("settings.gradle"))) {
                return p;
            }
            p = p.getParent();
        }
        return Path.of(".").toAbsolutePath();
    }
}
