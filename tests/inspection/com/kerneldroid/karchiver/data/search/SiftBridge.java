package com.kerneldroid.karchiver.data.search;

import java.io.FileDescriptor;
import java.io.FileInputStream;
import java.lang.reflect.Field;
import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Arrays;
import java.util.zip.ZipEntry;
import java.util.zip.ZipOutputStream;

/** Host JNI ABI check using an ordinary, local ZIP and an authorized read descriptor. */
public final class SiftBridge {
    public static native int siftScanIsolated(int fd, String nameHint, String request, ByteBuffer output);

    public static void main(String[] args) throws Exception {
        if (args.length != 1) throw new IllegalArgumentException("Provide feature-enabled host library");
        System.load(args[0]);
        Path file = Files.createTempFile("sift-inspection-", ".zip");
        try {
            try (ZipOutputStream zip = new ZipOutputStream(Files.newOutputStream(file))) {
                zip.putNextEntry(new ZipEntry("notes.txt"));
                zip.write("ordinary isolated search\n".getBytes(StandardCharsets.UTF_8));
                zip.closeEntry();
            }
            byte[] before = Files.readAllBytes(file);
            try (FileInputStream source = new FileInputStream(file.toFile())) {
                Field raw = FileDescriptor.class.getDeclaredField("fd");
                raw.setAccessible(true);
                int fd = raw.getInt(source.getFD());
                String request = "{\"needles\":[\"isolated\"],\"includeIndex\":true}";
                ByteBuffer output = ByteBuffer.allocateDirect(16 * 1024 * 1024);
                int result = siftScanIsolated(fd, "notes.zip", request, output);
                if (result <= 0 || result > output.capacity()) throw new AssertionError("Unexpected result " + result);
                byte[] bytes = new byte[result];
                output.get(bytes);
                String json = new String(bytes, StandardCharsets.UTF_8);
                if (!json.contains("\"format\":\"zip\"") || !json.contains("\"name\":\"notes.txt\"")
                        || !json.contains("\"term\":0") || !json.contains("ordinary isolated search"))
                    throw new AssertionError("Ordinary Sift response did not match");
            }
            if (!Arrays.equals(before, Files.readAllBytes(file))) throw new AssertionError("File changed");
            System.out.println("Isolated Sift direct-buffer JNI smoke test passed");
        } finally {
            Files.deleteIfExists(file);
        }
    }
}
