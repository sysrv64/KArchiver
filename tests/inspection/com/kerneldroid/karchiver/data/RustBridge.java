package com.kerneldroid.karchiver.data;

import java.io.FileDescriptor;
import java.io.FileInputStream;
import java.io.RandomAccessFile;
import java.lang.reflect.Field;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Arrays;
import java.util.zip.ZipEntry;
import java.util.zip.ZipOutputStream;

/**
 * Host-only JNI ABI smoke test: a minimal caller with the production native
 * method signature, not an alternative implementation of the Android bridge.
 * The reflection is confined to the test JVM for its own benign fixture FD.
 */
public final class RustBridge {
    public static native int inspectArchiveFd(
            int fd, String nameHint, byte[] password, ByteBuffer output);

    private static int rawFd(FileDescriptor descriptor) throws ReflectiveOperationException {
        Field field = FileDescriptor.class.getDeclaredField("fd");
        field.setAccessible(true);
        return field.getInt(descriptor);
    }

    private static void require(boolean condition, String message) {
        if (!condition) {
            throw new AssertionError(message);
        }
    }

    public static void main(String[] args) throws Exception {
        require(args.length == 1, "Provide the feature-enabled host library path");
        System.load(args[0]);

        Path directory = Files.createTempDirectory("inspection-jni-");
        Path archive = directory.resolve("fixture.zip");
        try {
            try (ZipOutputStream output = new ZipOutputStream(Files.newOutputStream(archive))) {
                output.putNextEntry(new ZipEntry("example.txt"));
                output.write(new byte[] {1, 2, 3});
                output.closeEntry();
            }
            byte[] before = Files.readAllBytes(archive);
            try (FileInputStream input = new FileInputStream(archive.toFile())) {
                int fd = rawFd(input.getFD());
                ByteBuffer frame = ByteBuffer.allocateDirect(1024).order(ByteOrder.BIG_ENDIAN);
                int size = inspectArchiveFd(fd, "fixture.zip", new byte[0], frame);
                require(size == 10 + 25 + "example.txt".length(), "Unexpected frame length: " + size);
                require(frame.getInt() == 0x4b414932 && frame.get() == 2
                        && frame.get() == 0 && frame.getInt() == 1, "Invalid frame header");
                int nameLength = frame.getInt();
                require(nameLength == "example.txt".length(), "Invalid name length");
                byte[] name = new byte[nameLength];
                frame.get(name);
                require(new String(name, StandardCharsets.UTF_8).equals("example.txt"),
                        "Incorrect catalog name");
                require(frame.getLong() == 3, "Incorrect catalog size");
                require(inspectArchiveFd(fd, "fixture.zip", new byte[0], ByteBuffer.allocate(1024)) < 0,
                        "Heap buffer must be refused");
                require(inspectArchiveFd(fd, "fixture.zip", new byte[0],
                        ByteBuffer.allocateDirect(1024).asReadOnlyBuffer()) == -1,
                        "Read-only output must be refused");
            }
            try (RandomAccessFile writable = new RandomAccessFile(archive.toFile(), "rw")) {
                require(inspectArchiveFd(rawFd(writable.getFD()), "fixture.zip", new byte[0],
                        ByteBuffer.allocateDirect(1024)) == -1, "Writable source must be refused");
            }
            require(Arrays.equals(before, Files.readAllBytes(archive)), "Archive must remain unchanged");
            System.out.println("Native archive inspection JNI smoke test passed");
        } finally {
            Files.deleteIfExists(archive);
            Files.deleteIfExists(directory);
        }
    }
}
