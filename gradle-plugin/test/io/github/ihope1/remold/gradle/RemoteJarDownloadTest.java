package io.github.ihope1.remold.gradle;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.sun.net.httpserver.HttpServer;
import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.IOException;
import java.io.OutputStream;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.nio.file.Files;
import java.util.Arrays;
import java.util.Random;
import java.util.zip.ZipEntry;
import java.util.zip.ZipOutputStream;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

class RemoteJarDownloadTest {

    @TempDir
    File dir;

    @Test
    void completeJarIsPublished() throws Exception {
        byte[] jar = jarBytes();
        File target = new File(dir, "agent.jar");

        assertTrue(download(jar, jar.length, target));

        assertArrayEquals(jar, Files.readAllBytes(target.toPath()));
        assertOnlyTargetRemains();
    }

    @Test
    void truncatedResponseLeavesNoCacheEntry() throws Exception {
        byte[] jar = jarBytes();
        File target = new File(dir, "agent.jar");

        assertFalse(download(Arrays.copyOf(jar, jar.length / 2), jar.length, target));

        assertFalse(target.exists());
        assertTrue(dir.list().length == 0, "partial file must be removed");
    }

    @Test
    void failedDownloadKeepsExistingJar() throws Exception {
        byte[] jar = jarBytes();
        File target = new File(dir, "agent.jar");
        Files.write(target.toPath(), jar);

        assertFalse(download(Arrays.copyOf(jar, jar.length / 2), jar.length, target));

        assertArrayEquals(jar, Files.readAllBytes(target.toPath()));
        assertOnlyTargetRemains();
    }

    @Test
    void nonJarResponseIsRejected() throws Exception {
        byte[] page = new byte[4096];
        Arrays.fill(page, (byte) 'x');
        File target = new File(dir, "agent.jar");

        assertFalse(download(page, page.length, target));

        assertFalse(target.exists());
    }

    @Test
    void truncatedCachedJarIsNotReusable() throws Exception {
        byte[] jar = jarBytes();
        File cached = new File(dir, "agent.jar");
        Files.write(cached.toPath(), jar);
        assertTrue(RemoldConfigResolver.isCompleteJar(cached));

        Files.write(cached.toPath(), Arrays.copyOf(jar, jar.length / 2));

        assertFalse(RemoldConfigResolver.isCompleteJar(cached));
    }

    private void assertOnlyTargetRemains() {
        assertArrayEquals(new String[]{"agent.jar"}, dir.list());
    }

    /** Serves {@code body} while declaring {@code declaredLength}, then closes the exchange. */
    private static boolean download(byte[] body, int declaredLength, File target) throws IOException {
        HttpServer server = HttpServer.create(new InetSocketAddress(InetAddress.getLoopbackAddress(), 0), 0);
        server.createContext("/agent.jar", exchange -> {
            exchange.sendResponseHeaders(200, declaredLength);
            OutputStream out = exchange.getResponseBody();
            out.write(body);
            out.flush();
            exchange.close();
        });
        server.start();
        try {
            String host = server.getAddress().getAddress().getHostAddress();
            if (host.contains(":")) host = "[" + host + "]";
            return RemoldConfigResolver.downloadRemoteJar(
                    "http://" + host + ":" + server.getAddress().getPort() + "/agent.jar", target);
        } finally {
            server.stop(0);
        }
    }

    private static byte[] jarBytes() throws IOException {
        byte[] payload = new byte[8192];
        new Random(1).nextBytes(payload);
        ByteArrayOutputStream bytes = new ByteArrayOutputStream();
        try (ZipOutputStream zip = new ZipOutputStream(bytes)) {
            zip.putNextEntry(new ZipEntry("payload.bin"));
            zip.write(payload);
            zip.closeEntry();
        }
        return bytes.toByteArray();
    }
}
