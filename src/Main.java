import java.io.IOException;
import java.net.URISyntaxException;
import java.nio.file.*;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Scanner;
import java.util.concurrent.Executors;
import java.util.stream.Stream;

import sqlog.SQLog;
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
        if (!Files.exists(configPath)) {
            throw new IOException("Unable to read configuration file: " + configPath);
        }
        String raw = Files.readString(configPath);
        if (raw.isBlank()) {
            return; // ไฟล์ว่าง ใช้ค่าเริ่มต้น (object ว่าง)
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
            ReadConfig();
            List<String> arg = emitConfig(args);
            if (MainConfig.optBoolean("debug", false)) {
                System.out.println("[Debug] Debug Mode");
            }
            mainExecute(arg);
        } catch (Exception e) {
            System.err.println("[Error] " + e.getMessage());
            System.exit(1);
        }
        System.exit(0);
    }
}