import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.nio.file.attribute.DosFileAttributeView;
import java.util.Comparator;
import java.util.HashSet;
import java.util.Set;
import java.util.zip.ZipEntry;
import java.util.zip.ZipInputStream;
import java.util.zip.ZipOutputStream;
import java.util.stream.Stream;

/** สำรอง data/config และกู้คืนลงโฟลเดอร์ใหม่ โดยตรวจ Zip Slip และขนาดข้อมูล */
public final class KitsBackup {
    private static final long MAX_RESTORE_BYTES = 20L * 1024 * 1024 * 1024;
    private static final int MAX_ENTRIES = 100_000;

    private KitsBackup() {}

    public static void create(Path applicationRoot, Path archive) throws IOException {
        Path root = applicationRoot.toAbsolutePath().normalize();
        Path destination = archive.toAbsolutePath().normalize();
        if (destination.startsWith(root.resolve("data")) || destination.startsWith(root.resolve("config"))) {
            throw new IOException("backup archive must be outside data and config directories");
        }
        Path parent = destination.getParent();
        if (parent != null) Files.createDirectories(parent);
        Path staged = Files.createTempFile(parent, ".kitshub-backup-", ".tmp");
        try {
            try (OutputStream file = Files.newOutputStream(staged, StandardOpenOption.TRUNCATE_EXISTING);
                 ZipOutputStream zip = new ZipOutputStream(file)) {
                for (String folder : new String[]{"data", "config"}) {
                    Path source = root.resolve(folder);
                    if (!Files.exists(source, LinkOption.NOFOLLOW_LINKS)) continue;
                    try (Stream<Path> paths = Files.walk(source)) {
                        for (Path path : paths.sorted().toList()) {
                            if (Files.isSymbolicLink(path)) throw new IOException("backup does not include symbolic links");
                            String entryName = root.relativize(path).toString().replace(path.getFileSystem().getSeparator(), "/");
                            if (Files.isDirectory(path, LinkOption.NOFOLLOW_LINKS)) {
                                zip.putNextEntry(new ZipEntry(entryName + "/"));
                                zip.closeEntry();
                            } else if (Files.isRegularFile(path, LinkOption.NOFOLLOW_LINKS)) {
                                zip.putNextEntry(new ZipEntry(entryName));
                                Files.copy(path, zip);
                                zip.closeEntry();
                            }
                        }
                    }
                }
            }
            Files.move(staged, destination);
        } catch (IOException e) {
            Files.deleteIfExists(staged);
            throw e;
        }
    }

    public static void restore(Path archive, Path destination) throws IOException {
        Path root = destination.toAbsolutePath().normalize();
        if (Files.exists(root, LinkOption.NOFOLLOW_LINKS)) {
            throw new IOException("restore destination must not already exist");
        }
        Files.createDirectories(root);
        Set<Path> extracted = new HashSet<>();
        long totalBytes = 0;
        int entries = 0;
        try (InputStream file = Files.newInputStream(archive); ZipInputStream zip = new ZipInputStream(file)) {
            ZipEntry entry;
            while ((entry = zip.getNextEntry()) != null) {
                if (++entries > MAX_ENTRIES) throw new IOException("backup contains too many entries");
                Path relative = Path.of(entry.getName()).normalize();
                if (relative.isAbsolute() || relative.toString().isBlank() || relative.startsWith("..")) {
                    throw new IOException("backup contains an invalid path");
                }
                String firstSegment = relative.getName(0).toString();
                if (!firstSegment.equals("data") && !firstSegment.equals("config")) {
                    throw new IOException("backup contains an unexpected top-level path");
                }
                Path target = root.resolve(relative).normalize();
                if (!target.startsWith(root) || !extracted.add(target)) {
                    throw new IOException("backup contains an unsafe or duplicate path");
                }
                if (entry.isDirectory()) {
                    Files.createDirectories(target);
                } else {
                    Files.createDirectories(target.getParent());
                    try (OutputStream output = Files.newOutputStream(
                            target, StandardOpenOption.CREATE_NEW, StandardOpenOption.WRITE)) {
                        byte[] buffer = new byte[64 * 1024];
                        int count;
                        while ((count = zip.read(buffer)) != -1) {
                            totalBytes += count;
                            if (totalBytes > MAX_RESTORE_BYTES) throw new IOException("backup exceeds restore size limit");
                            output.write(buffer, 0, count);
                        }
                    }
                }
                zip.closeEntry();
            }
        } catch (IOException e) {
            deleteTree(root);
            throw e;
        }
    }

    private static void deleteTree(Path path) throws IOException {
        try (Stream<Path> paths = Files.walk(path)) {
            for (Path item : paths.sorted(Comparator.reverseOrder()).toList()) {
                DosFileAttributeView dos = Files.getFileAttributeView(item, DosFileAttributeView.class,
                        LinkOption.NOFOLLOW_LINKS);
                if (dos != null) dos.setReadOnly(false);
                Files.deleteIfExists(item);
            }
        }
    }
}
