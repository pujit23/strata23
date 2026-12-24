package tech.pujit.strata.demo;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;

class RecordedDataProvenanceTest {

    @Test
    @DisplayName("dashboard-data.json carries required provenance fields and matches recorded benchmarks/results markdown tables")
    @SuppressWarnings("unchecked")
    void dashboardDataMatchesRecordedBenchmarksVerbatim() throws IOException {
        String rawJson;
        try (InputStream in = DemoHttpServer.class.getClassLoader().getResourceAsStream("dashboard-data.json")) {
            assertThat(in).isNotNull();
            rawJson = new String(in.readAllBytes(), StandardCharsets.UTF_8);
        }
        Map<String, Object> root = (Map<String, Object>) MiniJsonParser.parse(rawJson);
        Path repoRoot = Files.isDirectory(Path.of("benchmarks")) ? Path.of(".") : Path.of("..");

        List<String> sectionKeys = List.of(
            "stage1", "stage2UniformGate", "stage2ClusteredDiagnostic",
            "stage2SiftTrackA", "stage3PqGate", "stage3PqSweep", "stage4aWal", "stage4bSegments"
        );
        for (String key : sectionKeys) {
            Map<String, Object> sec = asMap(root.get(key));
            assertThat(sec.get("source").toString()).startsWith("benchmarks/results/");
            assertThat(sec.get("section").toString()).isNotBlank();
            assertThat(sec.get("commit").toString()).hasSize(7);
            assertThat(sec.get("scope").toString()).isNotBlank();
            assertThat(Files.isRegularFile(repoRoot.resolve(sec.get("source").toString()))).isTrue();
        }

        // Verify Stage 1 A/B mean values appear in benchmarks/results/stage1-baseline.md
        String md1 = Files.readString(repoRoot.resolve("benchmarks/results/stage1-baseline.md"));
        for (Object r : asList(asMap(root.get("stage1")).get("rows"))) {
            Map<String, Object> row = asMap(r);
            assertThat(md1).contains("`" + row.get("scenario") + "`");
            assertThat(md1).contains("`" + fmt3(num(row, "meanAMs")) + "`");
            assertThat(md1).contains("`" + fmt3(num(row, "meanBMs")) + "`");
        }

        // Verify Stage 2 uniform FAIL, clustered diagnostic, and SIFT Track A rows against stage2-hnsw.md
        String md2 = Files.readString(repoRoot.resolve("benchmarks/results/stage2-hnsw.md"));
        assertSectionMatchesMarkdown(asMap(root.get("stage2UniformGate")), md2);
        assertSectionMatchesMarkdown(asMap(root.get("stage2ClusteredDiagnostic")), md2);
        assertSectionMatchesMarkdown(asMap(root.get("stage2SiftTrackA")), md2);

        // Verify Stage 3 gate individual runs & sweep rows against stage3-pq.md
        String md3 = Files.readString(repoRoot.resolve("benchmarks/results/stage3-pq.md"));
        Map<String, Object> pqGate = asMap(root.get("stage3PqGate"));
        assertThat(md3).contains(String.format("%.4f", num(pqGate, "g2TieRecall")));
        assertThat(md3).contains("1,600,000 B").contains("51,200,000 B").contains("2,097,152 B");
        for (Object r : asList(asMap(root.get("stage3PqSweep")).get("rows"))) {
            Map<String, Object> row = asMap(r);
            assertThat(md3).contains(String.format("| %d | %d | %s |",
                Math.round(num(row, "mPq")), Math.round(num(row, "r")), row.get("mode")));
            assertThat(md3).contains(String.format("%.2f", num(row, "qps")));
        }

        // Verify Stage 4a & 4b recorded summary metrics against stage4a-wal.md and stage4b-segments.md
        String md4a = Files.readString(repoRoot.resolve("benchmarks/results/stage4a-wal.md"));
        Map<String, Object> wal = asMap(root.get("stage4aWal"));
        assertThat(md4a).contains("290.65 ± 4.15 ops/s").contains("105,729.60 ± 49,942.89 ops/s")
            .contains("1,079.05 ± 59.35 ms");
        assertThat(num(wal, "upsertBytes")).isEqualTo(541.0);
        assertThat(num(wal, "deleteBytes")).isEqualTo(25.0);

        String md4b = Files.readString(repoRoot.resolve("benchmarks/results/stage4b-segments.md"));
        Map<String, Object> seg = asMap(root.get("stage4bSegments"));
        assertThat(md4b).contains("1,603.52 ± 201.68 ms").contains("144.75 ± 12.51 ms")
            .contains("28.10 ± 2.74 ms").contains("1,077.20 ± 798.99 ms").contains("52,000,176 B");
        for (Object r : asList(seg.get("cleanSegmentSearch"))) {
            Map<String, Object> row = asMap(r);
            assertThat(md4b).contains(String.format("%.3f ± %.3f ms/query", num(row, "meanMs"), num(row, "sdMs")));
        }
    }

    private static void assertSectionMatchesMarkdown(Map<String, Object> sec, String md) {
        assertThat(md).contains((String) sec.get("commit"));
        for (Object r : asList(sec.get("rows"))) {
            Map<String, Object> row = asMap(r);
            assertThat(md).contains(String.format("%.4f", num(row, "tieRecall")));
            assertThat(md).contains(String.format("%.2f", num(row, "qps")));
            assertThat(md).contains(String.format("%.2fx", num(row, "speedup")));
        }
    }

    private static String fmt3(double v) {
        return String.format("%.3f", v);
    }

    private static double num(Map<String, Object> m, String key) {
        return ((Number) m.get(key)).doubleValue();
    }

    @SuppressWarnings("unchecked")
    private static Map<String, Object> asMap(Object o) {
        return (Map<String, Object>) o;
    }

    @SuppressWarnings("unchecked")
    private static List<Object> asList(Object o) {
        return (List<Object>) o;
    }

    /** Minimal strict JSON parser for test provenance verification. */
    private static final class MiniJsonParser {
        private final String s;
        private int pos;

        private MiniJsonParser(String s) {
            this.s = s;
        }

        static Object parse(String json) {
            MiniJsonParser p = new MiniJsonParser(json);
            Object v = p.readValue();
            p.skipWs();
            if (p.pos != p.s.length()) {
                throw new IllegalArgumentException("Trailing JSON content at " + p.pos);
            }
            return v;
        }

        private Object readValue() {
            skipWs();
            char c = s.charAt(pos);
            return switch (c) {
                case '{' -> readObject();
                case '[' -> readArray();
                case '"' -> readString();
                case 't' -> expect("true", Boolean.TRUE);
                case 'f' -> expect("false", Boolean.FALSE);
                case 'n' -> expect("null", null);
                default -> readNumber();
            };
        }

        private Map<String, Object> readObject() {
            pos++;
            Map<String, Object> map = new LinkedHashMap<>();
            skipWs();
            if (s.charAt(pos) == '}') {
                pos++;
                return map;
            }
            while (true) {
                skipWs();
                String k = readString();
                skipWs();
                if (s.charAt(pos++) != ':') {
                    throw new IllegalArgumentException("Expected ':' at " + pos);
                }
                map.put(k, readValue());
                skipWs();
                char next = s.charAt(pos++);
                if (next == '}') {
                    return map;
                }
                if (next != ',') {
                    throw new IllegalArgumentException("Expected ',' at " + pos);
                }
            }
        }

        private List<Object> readArray() {
            pos++;
            List<Object> list = new ArrayList<>();
            skipWs();
            if (s.charAt(pos) == ']') {
                pos++;
                return list;
            }
            while (true) {
                list.add(readValue());
                skipWs();
                char next = s.charAt(pos++);
                if (next == ']') {
                    return list;
                }
                if (next != ',') {
                    throw new IllegalArgumentException("Expected ',' at " + pos);
                }
            }
        }

        private String readString() {
            pos++;
            StringBuilder out = new StringBuilder();
            while (true) {
                char c = s.charAt(pos++);
                if (c == '"') {
                    return out.toString();
                }
                if (c == '\\') {
                    char esc = s.charAt(pos++);
                    out.append(switch (esc) {
                        case '"', '\\', '/' -> esc;
                        case 'b' -> '\b';
                        case 'f' -> '\f';
                        case 'n' -> '\n';
                        case 'r' -> '\r';
                        case 't' -> '\t';
                        case 'u' -> {
                            int cp = Integer.parseInt(s.substring(pos, pos + 4), 16);
                            pos += 4;
                            yield (char) cp;
                        }
                        default -> throw new IllegalArgumentException("Bad escape: " + esc);
                    });
                } else {
                    out.append(c);
                }
            }
        }

        private Object expect(String lit, Object val) {
            if (!s.startsWith(lit, pos)) {
                throw new IllegalArgumentException("Expected " + lit + " at " + pos);
            }
            pos += lit.length();
            return val;
        }

        private Double readNumber() {
            int start = pos;
            while (pos < s.length() && "-0123456789.eE+".indexOf(s.charAt(pos)) >= 0) {
                pos++;
            }
            return Double.valueOf(s.substring(start, pos));
        }

        private void skipWs() {
            while (pos < s.length() && Character.isWhitespace(s.charAt(pos))) {
                pos++;
            }
        }
    }
}
