import java.nio.file.Files;
import java.nio.file.Path;
import sqlog.SQLog;
import sqlog.SQLogError;

/** ตรวจ config เริ่มต้นและการย้ายค่า bind รุ่นเดิมให้เข้าถึง LAN ได้ */
public final class KitsBootstrapTest {
    public static void main(String[] args) throws Exception {
        Path freshRoot = Files.createTempDirectory("kitshub-bootstrap-fresh-");
        Path legacyRoot = Files.createTempDirectory("kitshub-bootstrap-legacy-");
        try {
            Main.MotherPath = freshRoot;
            Files.createDirectories(freshRoot.resolve("logs"));
            check(SQLog.loadLogs(freshRoot.resolve("logs")) == SQLogError.SUCCESS,
                    "SQLog initializes for first-run config creation");
            Main.ReadConfig();
            check(Main.MainConfig.getString("serverHost").equals("0.0.0.0"),
                    "new config listens for TCP clients on LAN interfaces");
            check(Main.MainConfig.getString("webHost").equals("0.0.0.0"),
                    "new config listens for web clients on LAN interfaces");
            check(Main.MainConfig.getBoolean("webTlsEnabled"),
                    "new LAN config enables TLS");
            check(Files.isRegularFile(freshRoot.resolve("config").resolve("config.json")),
                    "new config is persisted");

            Path legacyConfig = legacyRoot.resolve("config").resolve("config.json");
            Files.createDirectories(legacyConfig.getParent());
            Files.createDirectories(legacyRoot.resolve("logs"));
            check(SQLog.loadLogs(legacyRoot.resolve("logs")) == SQLogError.SUCCESS,
                    "SQLog initializes for config migration");
            Files.writeString(legacyConfig,
                    "{\"serverHost\":\"127.0.0.1\",\"webHost\":\"127.0.0.1\","
                            + "\"webTlsEnabled\":true,\"webPort\":8080}");
            Main.MotherPath = legacyRoot;
            Main.ReadConfig();
            check(Main.MainConfig.getString("serverHost").equals("0.0.0.0"),
                    "legacy default TCP bind migrates to LAN");
            check(Main.MainConfig.getString("webHost").equals("0.0.0.0"),
                    "legacy TLS web bind migrates to LAN");
            check(Main.MainConfig.getInt("configVersion") == 2,
                    "migrated config version is persisted");

            Files.writeString(legacyConfig,
                    Main.MainConfig.put("serverHost", "127.0.0.1")
                            .put("webHost", "127.0.0.1")
                            .put("configVersion", 2)
                            .toString(4));
            Main.ReadConfig();
            check(Main.MainConfig.getString("serverHost").equals("127.0.0.1"),
                    "explicit loopback binds remain configurable after migration");
            System.out.println("KitsBootstrapTest: OK");
        } finally {
            deleteTree(freshRoot);
            deleteTree(legacyRoot);
        }
    }

    private static void deleteTree(Path root) throws Exception {
        if (!Files.exists(root)) return;
        try (var paths = Files.walk(root)) {
            for (Path path : paths.sorted(java.util.Comparator.reverseOrder()).toList()) {
                Files.deleteIfExists(path);
            }
        }
    }

    private static void check(boolean condition, String message) {
        if (!condition) throw new AssertionError(message);
    }
}
