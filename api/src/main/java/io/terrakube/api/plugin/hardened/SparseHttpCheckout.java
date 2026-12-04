package io.terrakube.api.plugin.hardened;

import org.eclipse.jgit.api.Git;
import org.eclipse.jgit.lib.Constants;
import org.eclipse.jgit.lib.FileMode;
import org.eclipse.jgit.lib.ObjectId;
import org.eclipse.jgit.lib.Repository;
import org.eclipse.jgit.revwalk.RevWalk;
import org.eclipse.jgit.treewalk.TreeWalk;
import org.eclipse.jgit.transport.CredentialItem;
import org.eclipse.jgit.transport.CredentialsProvider;
import org.eclipse.jgit.transport.URIish;

import java.io.IOException;
import java.net.URI;
import java.net.URISyntaxException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Base64;
import java.util.List;

/** Native Git batches the lazy fetch of the blobs needed by the sparse working tree. */
final class SparseHttpCheckout {
    private final Path work;
    private final String source;
    private final String authorization;
    private String requestUrl;

    SparseHttpCheckout(Path work, String source, CredentialsProvider credentials) throws IOException {
        this.work = work;
        this.source = source;
        try {
            URI uri = new URI(source);
            if (uri.getHost() == null || uri.getRawUserInfo() != null || uri.getRawQuery() != null || uri.getRawFragment() != null) {
                throw new IOException("Expected an HTTP repository URL without embedded credentials, query or fragment");
            }
            CredentialItem.Username username = new CredentialItem.Username();
            CredentialItem.Password password = new CredentialItem.Password();
            if (credentials != null && !credentials.get(new URIish(source), username, password)) {
                throw new IOException("Cannot resolve HTTP repository credentials");
            }
            authorization = credentials == null ? null : "Authorization: Basic " + Base64.getEncoder().encodeToString(
                    (username.getValue() + ":" + new String(password.getValue())).getBytes(StandardCharsets.UTF_8));
            password.clear();
        } catch (URISyntaxException e) {
            throw new IOException("Invalid HTTP repository URL", e);
        }
    }

    String checkout(String branch, String pin) throws IOException {
        Path repository = work.resolve("repository");
        // Apply the operator's insteadOf mapping before scoping the transient authorization header.
        requestUrl = run(work, "ls-remote", "--get-url", "--", source).strip();
        if (!requestUrl.startsWith("https://") && !requestUrl.startsWith("http://")) {
            throw new IOException("Expected an HTTP Git transport after URL rewriting");
        }
        run(work, "clone", "--quiet", "--no-checkout", "--single-branch", "--depth=1",
                "--filter=blob:none", "--branch", branch, "--", source, repository.toString());
        try (Git git = Git.open(repository.toFile())) {
            Repository repo = git.getRepository();
            String revision = pin == null || pin.isBlank() ? Constants.HEAD : pin;
            if (ObjectId.isId(revision) && !repo.getObjectDatabase().has(ObjectId.fromString(revision))) {
                try {
                    run(repository, "fetch", "--quiet", "--depth=1", "origin", revision);
                } catch (IOException directFetch) {
                    try {
                        run(repository, "fetch", "--quiet", "--unshallow", "origin");
                    } catch (IOException historyFetch) {
                        historyFetch.addSuppressed(directFetch);
                        throw historyFetch;
                    }
                }
            }
            ObjectId id = repo.resolve(revision + "^{commit}");
            if (id == null) {
                throw new IOException("Cannot resolve the requested source commit");
            }
            try (RevWalk walk = new RevWalk(repo)) {
                var tree = walk.parseCommit(id).getTree();
                try (TreeWalk modules = TreeWalk.forPath(repo, ".gitmodules", tree);
                     TreeWalk ignore = TreeWalk.forPath(repo, ".terraformignore", tree)) {
                    if (modules != null) {
                        throw new IOException("Hardened source checkout requires a repository without submodules");
                    }
                    if (ignore != null) {
                        if (!ignore.getFileMode(0).equals(FileMode.REGULAR_FILE) && !ignore.getFileMode(0).equals(FileMode.EXECUTABLE_FILE)) {
                            throw new IOException("Expected .terraformignore to be a regular file");
                        }
                        String rules = run(repository, "cat-file", "blob", ignore.getObjectId(0).name());
                        Path patterns = repo.getDirectory().toPath().resolve("info/sparse-checkout");
                        Files.createDirectories(patterns.getParent());
                        Files.writeString(patterns, sparsePatterns(rules));
                        run(repository, "config", "core.sparseCheckout", "true");
                        run(repository, "config", "core.sparseCheckoutCone", "false");
                    }
                }
            }
            if (pin == null || pin.isBlank()) {
                run(repository, "reset", "--quiet", "--hard", id.name());
            } else {
                run(repository, "checkout", "--quiet", "--detach", id.name(), "--");
            }
            return id.name();
        }
    }

    // Sparse checkout takes inclusion patterns. Terraform ignores are ordered exclusion
    // patterns, with ! re-including a path and unanchored patterns matching at any depth.
    static String sparsePatterns(String rules) throws IOException {
        StringBuilder result = new StringBuilder("/*\n");
        for (String line : rules.lines().toList()) {
            String pattern = line.strip();
            if (pattern.isEmpty() || pattern.startsWith("#")) {
                continue;
            }
            boolean include = pattern.startsWith("!");
            if (include) {
                pattern = pattern.substring(1);
            }
            if (pattern.isEmpty()) {
                throw new IOException("Empty negation in .terraformignore");
            }
            if (!include) {
                result.append('!');
            }
            if (!pattern.startsWith("/")) {
                result.append("**/");
            }
            result.append(pattern);
            if (pattern.endsWith("/")) {
                result.append("**");
            }
            result.append('\n');
        }
        return result.toString();
    }

    private String run(Path directory, String... args) throws IOException {
        List<String> command = new ArrayList<>(List.of("git", "-c", "credential.helper=", "-c", "core.hooksPath=/dev/null",
                "-c", "http.followRedirects=false", "-c", "submodule.recurse=false"));
        var builder = new ProcessBuilder().directory(directory.toFile());
        builder.environment().put("GIT_ALLOW_PROTOCOL", "https:http");
        builder.environment().put("GIT_TERMINAL_PROMPT", "0");
        // The CA buildpack publishes private CA bindings in SSL_CERT_DIR. libcurl
        // reads this directory through Git's SSL configuration.
        if (System.getenv("SSL_CERT_DIR") != null) {
            builder.environment().putIfAbsent("GIT_SSL_CAPATH", System.getenv("SSL_CERT_DIR"));
        }
        if (authorization != null && requestUrl != null) {
            command.add("--config-env=http." + requestUrl + ".extraHeader=TERRAKUBE_GIT_AUTHORIZATION");
            builder.environment().put("TERRAKUBE_GIT_AUTHORIZATION", authorization);
        }
        command.addAll(List.of(args));
        // Keep diagnostics separate from commands whose stdout is repository data.
        Path errors = work.resolve("git-stderr");
        Process process = builder.command(command).redirectError(errors.toFile()).start();
        try {
            process.getOutputStream().close();
            String output = new String(process.getInputStream().readAllBytes(), StandardCharsets.UTF_8);
            if (process.waitFor() != 0) {
                throw new IOException("Git " + args[0] + " failed: " + Files.readString(errors).strip());
            }
            return output;
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new IOException("Interrupted during Git " + args[0], e);
        } finally {
            process.destroyForcibly();
        }
    }
}
