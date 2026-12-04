package io.terrakube.api.plugin.hardened;

import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpServer;
import org.eclipse.jgit.api.Git;
import org.eclipse.jgit.lib.ObjectId;
import org.eclipse.jgit.transport.UsernamePasswordCredentialsProvider;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.IOException;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Arrays;
import java.util.Base64;
import java.util.zip.GZIPInputStream;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class SparseHttpCheckoutTest {
    @TempDir Path directory;
    private HttpServer server;
    private String first;
    private String tip;
    private ObjectId ignoredBlob;
    private final UsernamePasswordCredentialsProvider credentials =
            new UsernamePasswordCredentialsProvider("fixture", "test-password");

    @BeforeEach
    void startRepository() throws Exception {
        Path root = directory.resolve("origin.git");
        try (Git git = Git.init().setInitialBranch("main").setDirectory(root.toFile()).call()) {
            var config = git.getRepository().getConfig();
            config.setBoolean("uploadpack", null, "allowFilter", true);
            config.save();
            Files.writeString(root.resolve("large.txt"), "not a Terraform input");
            Files.createDirectories(root.resolve("env"));
            Files.writeString(root.resolve("env/main.tf"), "first");
            Path script = Files.writeString(root.resolve("env/run"), "#!/bin/sh\n");
            script.toFile().setExecutable(true);
            git.add().addFilepattern(".").call();
            first = git.commit().setMessage("source").setAuthor("t", "t@t").call().name();
            ignoredBlob = git.getRepository().resolve(first + ":large.txt");
            Files.writeString(root.resolve(".terraformignore"), "# omit everything except env\n*\n!/env/**\n");
            Files.writeString(root.resolve("env/main.tf"), "second");
            git.add().addFilepattern(".").call();
            tip = git.commit().setMessage("select inputs").setAuthor("t", "t@t").call().name();
            git.tag().setName("release").call();
        }
        server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext("/", this::serveGit);
        server.start();
    }

    @AfterEach
    void stop() {
        server.stop(0);
    }

    @Test
    void fetchesOnlySelectedBlobsAndPreservesHeadAndFileModes() throws Exception {
        assertThat(checkout().checkout("main", tip)).isEqualTo(tip);
        Path repo = directory.resolve("repository");
        assertThat(Files.readString(repo.resolve("env/main.tf"))).isEqualTo("second");
        assertThat(Files.isExecutable(repo.resolve("env/run"))).isTrue();
        assertThat(repo.resolve("large.txt")).doesNotExist();
        try (Git git = Git.open(repo.toFile())) {
            assertThat(git.getRepository().resolve("HEAD").name()).isEqualTo(tip);
            assertThat(git.getRepository().getObjectDatabase().has(ignoredBlob)).isFalse();
            assertThat(git.getRepository().getObjectDatabase().getShallowCommits()).isNotEmpty();
        }
        assertThat(Files.readString(repo.resolve(".git/config"))).doesNotContain("test-password", "extraHeader");
    }

    @Test
    void readsTheIgnoreRulesFromThePinAndKeepsTheFullTreeWithoutAFile() throws Exception {
        assertThat(checkout().checkout("main", first)).isEqualTo(first);
        Path repo = directory.resolve("repository");
        assertThat(Files.readString(repo.resolve("env/main.tf"))).isEqualTo("first");
        assertThat(repo.resolve("large.txt")).isRegularFile();
    }

    @Test
    void resolvesAnUnpinnedTag() throws Exception {
        assertThat(checkout().checkout("release", null)).isEqualTo(tip);
        assertThat(directory.resolve("repository/env/main.tf")).isRegularFile();
    }

    @Test
    void hidingGitmodulesDoesNotBypassTheSubmoduleCheck() throws Exception {
        Path root = directory.resolve("origin.git");
        try (Git git = Git.open(root.toFile())) {
            Files.writeString(root.resolve(".gitmodules"), "");
            git.add().addFilepattern(".gitmodules").call();
            git.commit().setMessage("submodule").setAuthor("t", "t@t").call();
        }
        assertThatThrownBy(() -> checkout().checkout("main", null)).isInstanceOf(IOException.class)
                .hasMessageContaining("without submodules");
    }

    private SparseHttpCheckout checkout() throws IOException {
        return new SparseHttpCheckout(directory, "http://127.0.0.1:" + server.getAddress().getPort() + "/origin.git", credentials);
    }

    // Exercise native Git's protocol negotiation and credential use, including lazy blob fetches.
    private void serveGit(HttpExchange exchange) throws IOException {
        try (exchange) {
            String basic = Base64.getEncoder().encodeToString("fixture:test-password".getBytes(StandardCharsets.UTF_8));
            if (!("Basic " + basic).equals(exchange.getRequestHeaders().getFirst("Authorization"))) {
                exchange.getResponseHeaders().set("WWW-Authenticate", "Basic realm=\"fixture\"");
                exchange.sendResponseHeaders(401, -1);
                return;
            }
            var builder = new ProcessBuilder("git", "http-backend").redirectError(ProcessBuilder.Redirect.INHERIT);
            var env = builder.environment();
            env.put("GIT_PROJECT_ROOT", directory.toString());
            env.put("GIT_HTTP_EXPORT_ALL", "1");
            env.put("PATH_INFO", exchange.getRequestURI().getPath());
            env.put("QUERY_STRING", java.util.Objects.toString(exchange.getRequestURI().getRawQuery(), ""));
            env.put("REQUEST_METHOD", exchange.getRequestMethod());
            env.put("CONTENT_TYPE", java.util.Objects.toString(exchange.getRequestHeaders().getFirst("Content-Type"), ""));
            env.put("HTTP_GIT_PROTOCOL", java.util.Objects.toString(exchange.getRequestHeaders().getFirst("Git-Protocol"), ""));
            Process process = builder.start();
            try (var input = process.getOutputStream()) {
                var body = exchange.getRequestBody();
                if ("gzip".equals(exchange.getRequestHeaders().getFirst("Content-Encoding"))) {
                    body = new GZIPInputStream(body);
                }
                body.transferTo(input);
            }
            byte[] response = process.getInputStream().readAllBytes();
            String wire = new String(response, StandardCharsets.ISO_8859_1);
            int split = wire.indexOf("\r\n\r\n");
            for (String header : wire.substring(0, split).split("\r\n")) {
                int colon = header.indexOf(':');
                exchange.getResponseHeaders().set(header.substring(0, colon), header.substring(colon + 1).strip());
            }
            byte[] body = Arrays.copyOfRange(response, split + 4, response.length);
            exchange.sendResponseHeaders(200, body.length);
            exchange.getResponseBody().write(body);
        }
    }
}
