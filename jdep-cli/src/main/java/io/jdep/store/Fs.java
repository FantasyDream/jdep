package io.jdep.store;

import io.jdep.JdepException;

import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.nio.channels.FileChannel;
import java.nio.channels.FileLock;
import java.nio.file.FileVisitResult;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.nio.file.SimpleFileVisitor;
import java.nio.file.StandardOpenOption;
import java.nio.file.attribute.BasicFileAttributes;
import java.nio.file.attribute.PosixFilePermission;
import java.util.Set;
import java.util.stream.Stream;

public final class Fs {
    private static final Set<PosixFilePermission> READ_ONLY = Set.of(
            PosixFilePermission.OWNER_READ,
            PosixFilePermission.GROUP_READ,
            PosixFilePermission.OTHERS_READ
    );

    private Fs() {
    }

    public static void deleteRecursive(Path root) {
        if (root == null || !Files.exists(root, LinkOption.NOFOLLOW_LINKS)) {
            return;
        }
        try {
            if (Files.isSymbolicLink(root) || !Files.isDirectory(root, LinkOption.NOFOLLOW_LINKS)) {
                makeWritable(root);
                Files.deleteIfExists(root);
                return;
            }
            Files.walkFileTree(root, new SimpleFileVisitor<>() {
                @Override
                public FileVisitResult visitFile(Path file, BasicFileAttributes attrs) throws IOException {
                    if (!attrs.isSymbolicLink()) {
                        makeWritable(file);
                    }
                    Files.deleteIfExists(file);
                    return FileVisitResult.CONTINUE;
                }

                @Override
                public FileVisitResult postVisitDirectory(Path dir, IOException exc) throws IOException {
                    if (exc != null) {
                        throw exc;
                    }
                    makeWritable(dir);
                    Files.deleteIfExists(dir);
                    return FileVisitResult.CONTINUE;
                }
            });
        } catch (IOException ex) {
            throw new JdepException("删除失败: " + root, ex);
        }
    }

    public static boolean deleteQuietly(Path root) {
        try {
            deleteRecursive(root);
            return true;
        } catch (RuntimeException ex) {
            return false;
        }
    }

    public static void copyRecursive(Path source, Path target) {
        try (Stream<Path> walk = Files.walk(source)) {
            for (Path path : walk.toList()) {
                Path dest = target.resolve(source.relativize(path));
                if (Files.isDirectory(path)) {
                    Files.createDirectories(dest);
                } else if (Files.isRegularFile(path)) {
                    Files.createDirectories(dest.getParent());
                    Files.copy(path, dest);
                }
            }
        } catch (IOException ex) {
            throw new JdepException("复制失败: " + source, ex);
        }
    }

    public static <T> T withLock(Path lockFile, java.util.concurrent.Callable<T> action) {
        try {
            Files.createDirectories(lockFile.getParent());
            try (FileChannel channel = FileChannel.open(lockFile, StandardOpenOption.CREATE, StandardOpenOption.WRITE);
                 FileLock ignored = channel.lock()) {
                return action.call();
            }
        } catch (JdepException ex) {
            throw ex;
        } catch (Exception ex) {
            throw new JdepException(ex.getMessage() == null ? "文件锁失败: " + lockFile : ex.getMessage(), ex);
        }
    }

    public static void setReadOnly(Path root) {
        try (Stream<Path> walk = Files.walk(root)) {
            for (Path path : walk.filter(p -> Files.isRegularFile(p, LinkOption.NOFOLLOW_LINKS)).toList()) {
                try {
                    Files.setPosixFilePermissions(path, READ_ONLY);
                } catch (UnsupportedOperationException ex) {
                    path.toFile().setReadOnly();
                }
            }
        } catch (IOException ex) {
            throw new JdepException("设置只读失败: " + root, ex);
        }
    }

    public static void copy(InputStream in, OutputStream out) throws IOException {
        in.transferTo(out);
    }

    private static void makeWritable(Path path) {
        try {
            path.toFile().setWritable(true, false);
        } catch (SecurityException ignored) {
        }
    }
}
