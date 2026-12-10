import java.io.IOException;
import java.net.URISyntaxException;
import java.nio.file.*;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Scanner;
import java.util.concurrent.Executors;
import java.util.stream.Stream;

import sqlog.SQLog;
import sqlog.SQLogError;
import sqlog.SQLogEngine;

class PathObject {
    public String type = "";
    public String name = "";
    public Path RealPath;
    public int id = 0;
}

public class Main {
    static Path MotherPath;
    static Path CurrentPath;

    static final Map<String, List<String>> emitConfigMap = Map.of(
        "-d", List.of("bool", "debug"),
        "--name", List.of("string", "name"),
        "--path", List.of("string", "path")
    );
    static ArrayList<PathObject> PathSaves = new ArrayList<>();

    // ใช้ Json.JsonObject แทน Map เดิม
    static Json.JsonObject MainConfig = new Json.JsonObject();
    private static boolean loggingReady;

    private static Json.JsonObject defaultConfig() {
        return new Json.JsonObject()
                .put("configVersion", 2)
                .put("debug", false)
                .put("targetHost", "127.0.0.1")
                .put("targetPort", 6000)
                .put("serverHost", "0.0.0.0")
                .put("serverPort", 6000)
                .put("MaxUserThread", 10)
                .put("webHost", "0.0.0.0")
                .put("webPort", 8080)
                .put("webThreads", 8)
                .put("webTlsEnabled", true)
                .put("webKeyStore", "")
                .put("webKeyStoreType", "PKCS12")
                .put("webKeyStorePassword", "")
                .put("gitHttpBackend", "")
                .put("maxTransferBytes", KitsServer.MAX_UPLOAD);
    }

    private static void writeConfig(Path configPath, Json.JsonObject config) throws IOException {
        Path temporary = Files.createTempFile(configPath.getParent(), "config-", ".tmp");
        try {
            Files.writeString(temporary, config.toString(4), StandardCharsets.UTF_8);
            setPrivatePermissions(temporary);
            try {
                Files.move(temporary, configPath, StandardCopyOption.ATOMIC_MOVE,
                        StandardCopyOption.REPLACE_EXISTING);
            } catch (AtomicMoveNotSupportedException e) {
                Files.move(temporary, configPath, StandardCopyOption.REPLACE_EXISTING);
            }
        } finally {
            Files.deleteIfExists(temporary);
        }
        setPrivatePermissions(configPath);
    }

    private static void setPrivatePermissions(Path path) throws IOException {
        try {
            Files.setPosixFilePermissions(path, java.nio.file.attribute.PosixFilePermissions
                    .fromString("rw-------"));
        } catch (UnsupportedOperationException ignored) {
            // Windows does not expose POSIX permission bits.
        }
    }

    static String input(String prompt) {
        System.out.print(prompt);
        Scanner scanner = new Scanner(System.in);
        return scanner.hasNextLine() ? scanner.nextLine() : "";
    }

    static List<String> split(String data, char target) {
        List<String> result = new ArrayList<>();
        StringBuilder current = new StringBuilder();
        for (int i = 0; i < data.length(); i++) {
            char c = data.charAt(i);
            if (c == target) {
                result.add(current.toString());
                current.setLength(0);
            } else {
                current.append(c);
            }
        }
        if (current.length() > 0) {
            result.add(current.toString());
        }
        return result;
    }

    // อ่าน config/config.json แล้ว parse เข้า MainConfig
    static void ReadConfig() throws IOException {
        Path configPath = MotherPath.resolve("config").resolve("config.json");
        Files.createDirectories(configPath.getParent());
        if (!Files.exists(configPath)) {
            MainConfig = defaultConfig();
            writeConfig(configPath, MainConfig);
            logMainInfo("config", "Created LAN-ready default configuration at " + configPath);
            System.out.println("[Log] Created default LAN server configuration: " + configPath);
            return;
        }
        String raw = Files.readString(configPath);
        if (raw.isBlank()) {
            throw new IOException("Configuration file is empty: " + configPath);
        }
        Object parsed;
        try {
            parsed = Json.parse(raw);
        } catch (Json.JsonParseException e) {
            throw new IOException("Invalid JSON in " + configPath + ": " + e.getMessage());
        }
        if (!(parsed instanceof Json.JsonObject)) {
            throw new IOException("config.json must be a JSON object: " + configPath);
        }
        MainConfig = (Json.JsonObject) parsed;

        Json.JsonObject defaults = defaultConfig();
        int originalVersion = MainConfig.optInt("configVersion", 0);
        boolean changed = false;
        for (var entry : defaults) {
            if (!MainConfig.has(entry.getKey())) {
                MainConfig.put(entry.getKey(), entry.getValue());
                changed = true;
            }
        }
        if (originalVersion < 2) {
            if ("127.0.0.1".equals(MainConfig.optString("serverHost", ""))) {
                MainConfig.put("serverHost", "0.0.0.0");
                changed = true;
            }
            if (MainConfig.optBoolean("webTlsEnabled", false)
                    && "127.0.0.1".equals(MainConfig.optString("webHost", ""))) {
                MainConfig.put("webHost", "0.0.0.0");
                changed = true;
            }
            MainConfig.put("configVersion", 2);
            changed = true;
        }
        if (changed) {
            writeConfig(configPath, MainConfig);
            logMainInfo("config", "Updated configuration defaults and LAN bind settings");
        }
    }

    private static void logMainInfo(String category, String message) throws IOException {
        SQLogError result = SQLog.logInfo(category, message);
        if (result != SQLogError.SUCCESS) throw new IOException("SQLog write failed: " + result);
    }

    private static void initializeLogging() throws IOException {
        Path logDirectory = MotherPath.resolve("logs");
        Files.createDirectories(logDirectory);
        SQLogError result = SQLog.loadLogs(logDirectory);
        if (result != SQLogError.SUCCESS) {
            throw new IOException("Unable to initialize SQLog in " + logDirectory + ": " + result);
        }
        loggingReady = true;
        logMainInfo("Main", "KitsHub process started");
    }

    // อาร์กิวเมนต์จาก command line จะเขียนทับค่าที่อ่านมาจาก config.json
    static List<String> emitConfig(String[] args) {
        List<String> arg = new ArrayList<>();
        for (String current : args) {
            List<String> parse = split(current, '=');
            if (parse.isEmpty()) {
                continue;
            }
            if (!emitConfigMap.containsKey(parse.get(0))) {
                arg.add(parse.get(0));
                continue;
            }
            String type = emitConfigMap.get(parse.get(0)).get(0);
            String key = emitConfigMap.get(parse.get(0)).get(1);
            if (parse.size() < 2) {
                if (!type.equals("bool")) {
                    System.out.println("[Error] When providing parameters that are not Boolean, the format must be <key>=<value>");
                    System.out.println("[Error] " + current);
                    System.exit(1);
                }
                MainConfig.put(key, true);
            } else {
                String val = parse.get(1);
                switch (type) {
                    case "bool" -> MainConfig.put(key, val.equals("true") || val.equals("1"));
                    case "int" -> MainConfig.put(key, Integer.parseInt(val));
                    case "char" -> {
                        if (!val.isEmpty()) {
                            MainConfig.put(key, String.valueOf(val.charAt(0)));
                        }
                    }
                    case "string" -> MainConfig.put(key, val);
                    default -> { }
                }
            }
        }
        return arg;
    }

    static String readFile(String path) throws IOException {
        return Files.readString(Paths.get(path));
    }

    public static void loadListPath(Path TargetPath) {
        try (Stream<Path> stream = Files.list(TargetPath)) {
            stream.forEach(path -> {
                PathObject PathObjectBuffer = new PathObject();
                if (Files.isDirectory(path)) {
                    if (MainConfig.getBoolean("debug")) {
                        System.out.println("[DIR]  " + path.getFileName());
                    }
                    PathObjectBuffer.RealPath = path.toAbsolutePath().normalize();
                    PathObjectBuffer.type = "DIR";
                    PathObjectBuffer.name = path.getFileName().toString();
                } else {
                    if (MainConfig.getBoolean("debug")) {
                        System.out.println("[FILE] " + path.getFileName());
                    }
                    PathObjectBuffer.RealPath = path.toAbsolutePath().normalize();
                    PathObjectBuffer.type = "FILE"; // แก้ไขจาก "DIR" เป็น "FILE" แล้ว
                    PathObjectBuffer.name = path.getFileName().toString();
                }
                PathSaves.add(PathObjectBuffer);
            });
        } catch (Exception e) {
            e.printStackTrace();
        }
    }

    static void printUsage() {
        System.out.println("Usage:");
        System.out.println("  [run] server");
        System.out.println("  [run] client ping");
        System.out.println("  [run] client reg");
        System.out.println("  [run] client login");
        System.out.println("  [run] client put <file>");
        System.out.println("  [run] client repo create <name>");
        System.out.println("  [run] client repo list");
        System.out.println("  [run] client repo files <repository>");
        System.out.println("  [run] client repo put <repository> <local-file> [remote-path]");
        System.out.println("  [run] client repo get <repository> <remote-path> [local-file]");
        System.out.println("  [run] client repo visibility <repository> <private|public>");
        System.out.println("  [run] client repo share <repository> <username> <reader|writer>");
        System.out.println("  [run] client repo unshare <repository> <username>");
        System.out.println("  [run] client repo rename <repository> <new-name>");
        System.out.println("  [run] client repo delete <repository>");
        System.out.println("  [run] backup <archive.zip>");
        System.out.println("  [run] restore <archive.zip> <new-destination>");
    }

    static void mainExecute(List<String> args) throws Exception {
        if (args.isEmpty()) {
            printUsage();
            return;
        }

        if (args.get(0).equals("server")) {
            KitsServer server = new KitsServer();
            server.MainConfig = MainConfig;
            server.MotherPath = MotherPath;
            server.executor = Executors.newFixedThreadPool(MainConfig.getInt("MaxUserThread"));
            System.out.println("[Log] Running server...");
            logMainInfo("Main", "Starting KitsHub TCP and web servers");
            server.run();
            return;
        }

        if (args.get(0).equals("client")) {
            KitsClient client = new KitsClient();
            client.MainConfig = MainConfig;
            client.MotherPath = MotherPath;
            client.run(args);      // client.run จะ remove "client" ออกเอง
            return;
        }

        if (args.get(0).equals("backup")) {
            if (args.size() != 2) throw new IllegalArgumentException("usage: backup <archive.zip>");
            KitsBackup.create(MotherPath, Paths.get(args.get(1)));
            System.out.println("[Log] Backup created: " + args.get(1));
            return;
        }

        if (args.get(0).equals("restore")) {
            if (args.size() != 3) throw new IllegalArgumentException("usage: restore <archive.zip> <new-destination>");
            KitsBackup.restore(Paths.get(args.get(1)), Paths.get(args.get(2)));
            System.out.println("[Log] Backup restored to: " + args.get(2));
            return;
        }

        System.out.println("[Error] Unknown command: " + args.get(0));
        printUsage();
    }

    public static void main(String[] args) {
        try {
            Path codePath = Paths.get(Main.class.getProtectionDomain().getCodeSource().getLocation().toURI())
                    .toAbsolutePath().normalize();
            MotherPath = codePath.getParent() != null && codePath.getParent().getParent() != null
                    ? codePath.getParent()
                    : codePath;
        } catch (URISyntaxException | SecurityException | NullPointerException e) {
            MotherPath = Paths.get("").toAbsolutePath();
        }
        CurrentPath = Paths.get("").toAbsolutePath();

        try {
            initializeLogging();
            ReadConfig();
            List<String> arg = emitConfig(args);
            if (MainConfig.optBoolean("debug", false)) {
                System.out.println("[Debug] Debug Mode");
            }
            mainExecute(arg);
        } catch (Exception e) {
            if (loggingReady && SQLog.logError("Main", e.toString()) != SQLogError.SUCCESS) {
                System.err.println("[Error] SQLog write failed while recording startup error");
            }
            System.err.println("[Error] " + e.getMessage());
            System.exit(1);
        }
        System.exit(0);
    }
}