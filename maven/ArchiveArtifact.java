import java.net.URI;
import java.net.http.*;
import java.nio.charset.StandardCharsets;
import java.util.*;
import java.util.regex.*;

/**
 * Moves one team artifact from the sneakymouse Maven repository to the private archived repository.
 *
 * Reposilite has no move, and these jars are backed up nowhere else, so the move is: copy every file,
 * read each copy back and compare it byte for byte, and only when every file matches delete the originals.
 * Any mismatch or error stops before the first delete. A rerun after a failed delete finishes the job:
 * files already in archived with the same bytes count as copied.
 *
 * Environment: ARTIFACT_ID, MAVEN_USERNAME, MAVEN_PASSWORD, DRY_RUN (anything but "false" lists only).
 * A dry run reads only from sneakymouse, so a read token is enough for it. Prints no secret.
 */
public class ArchiveArtifact {
    static final String HOST = "https://maven.sneakyrp.com";
    static final String GROUP = "io/github/team-sneakymouse";
    static final String SOURCE = "sneakymouse";
    static final String TARGET = "archived";
    static final Pattern ENTRY = Pattern.compile("\\{\"name\":\"([^\"]+)\"[^{}]*?\"type\":\"(FILE|DIRECTORY)\"\\}");

    static HttpClient http = HttpClient.newBuilder().followRedirects(HttpClient.Redirect.NEVER).build();
    static String auth;

    public static void main(String[] args) throws Exception {
        String artifact = env("ARTIFACT_ID");
        if (!artifact.matches("[A-Za-z0-9][A-Za-z0-9._-]*") || artifact.contains("..")) {
            fail("Not an artifact id: " + artifact);
        }
        auth = "Basic " + Base64.getEncoder().encodeToString(
                (env("MAVEN_USERNAME") + ":" + env("MAVEN_PASSWORD")).getBytes(StandardCharsets.UTF_8));
        boolean dryRun = !"false".equals(System.getenv("DRY_RUN"));
        String base = GROUP + "/" + artifact;

        List<String> files = new ArrayList<>();
        if (!list(SOURCE, base, files)) {
            fail("Nothing to move: " + SOURCE + "/" + base + " does not exist (wrong id, or already moved).");
        }
        if (files.isEmpty()) fail("Nothing to move: " + SOURCE + "/" + base + " has no files.");
        // Version folders first, the artifact's own maven-metadata.xml last: if a delete fails halfway,
        // the metadata left behind still lists the versions that are partly gone, and a rerun finishes them.
        files.sort(Comparator.comparing((String f) -> !f.contains("/")).thenComparing(f -> f));
        Set<String> versions = new TreeSet<>();
        for (String f : files) if (f.contains("/")) versions.add(f.substring(0, f.indexOf('/')));
        System.out.printf("%s/%s: %d files in %d versions%n", SOURCE, base, files.size(), versions.size());
        for (String v : versions) System.out.println("  " + v);

        if (dryRun) {
            System.out.println("Dry run: nothing copied or deleted. Run again with dry-run off to move it.");
            return;
        }

        // Copy and verify everything before touching the originals.
        int copied = 0, alreadyThere = 0;
        for (String f : files) {
            byte[] original = get(SOURCE, base + "/" + f);
            if (original == null) fail("Could not read " + SOURCE + "/" + base + "/" + f + ". Nothing was deleted.");
            byte[] existing = get(TARGET, base + "/" + f);
            if (existing != null && Arrays.equals(existing, original)) {
                alreadyThere++;
                continue;
            }
            if (existing != null) {
                fail(TARGET + "/" + base + "/" + f + " already exists with different content. Nothing was deleted.");
            }
            put(TARGET, base + "/" + f, original);
            byte[] copy = get(TARGET, base + "/" + f);
            if (copy == null || !Arrays.equals(copy, original)) {
                fail("The copy of " + f + " in " + TARGET + " does not match the original. Nothing was deleted.");
            }
            copied++;
        }
        System.out.printf("Copied and verified %d files (%d were already in %s with the same content).%n",
                copied, alreadyThere, TARGET);

        System.out.println("Deleting the originals from " + SOURCE + ". From here on, every file is safe in " + TARGET + ".");
        for (String f : files) delete(SOURCE, base + "/" + f);
        for (String v : versions) deleteDirectory(SOURCE, base + "/" + v);
        deleteDirectory(SOURCE, base);

        List<String> left = new ArrayList<>();
        if (list(SOURCE, base, left) && !left.isEmpty()) {
            fail("Deleted from " + SOURCE + " but " + left.size() + " files are still listed: " + left
                    + ". Every file is safe in " + TARGET + "; rerun to finish.");
        }
        System.out.printf("Moved %s to %s/%s.%n", artifact, TARGET, base);
    }

    /** Adds the paths of all files under dir, relative to it. False when dir does not exist. */
    static boolean list(String repo, String dir, List<String> into) throws Exception {
        return list(repo, dir, "", into);
    }

    static boolean list(String repo, String dir, String prefix, List<String> into) throws Exception {
        HttpResponse<String> r = send(request(repo, "api/maven/details/", dir + prefix).GET(),
                HttpResponse.BodyHandlers.ofString());
        if (r.statusCode() == 404) return false;
        expect(r, "list " + repo + "/" + dir + prefix, 200);
        int start = r.body().indexOf("\"files\":[");
        if (start < 0) fail("Unexpected listing for " + repo + "/" + dir + prefix + " (no files array).");
        Matcher m = ENTRY.matcher(r.body().substring(start));
        while (m.find()) {
            String name = m.group(1);
            if (name.contains("/") || name.equals("..") || name.equals(".")) fail("Unexpected file name in listing: " + name);
            String rel = prefix.isEmpty() ? name : prefix.substring(1) + "/" + name;
            if (m.group(2).equals("DIRECTORY")) {
                if (!prefix.isEmpty()) fail("Unexpected nested folder " + rel + ": a team artifact has only version folders.");
                list(repo, dir, "/" + name, into);
            } else {
                into.add(rel);
            }
        }
        return true;
    }

    /** The file's bytes, or null when it does not exist. */
    static byte[] get(String repo, String path) throws Exception {
        HttpResponse<byte[]> r = send(request(repo, "", path).GET(), HttpResponse.BodyHandlers.ofByteArray());
        if (r.statusCode() == 404) return null;
        expect(r, "read " + repo + "/" + path, 200);
        return r.body();
    }

    static void put(String repo, String path, byte[] body) throws Exception {
        expect(send(request(repo, "", path).PUT(HttpRequest.BodyPublishers.ofByteArray(body)),
                HttpResponse.BodyHandlers.discarding()), "write " + repo + "/" + path, 200, 201, 204);
    }

    static void delete(String repo, String path) throws Exception {
        expect(send(request(repo, "", path).DELETE(), HttpResponse.BodyHandlers.discarding()),
                "delete " + repo + "/" + path, 200, 204, 404);
    }

    /** Removes an emptied folder. Some Reposilite versions drop empty folders by themselves, so 404 is fine. */
    static void deleteDirectory(String repo, String path) throws Exception {
        HttpResponse<Void> r = send(request(repo, "", path).DELETE(), HttpResponse.BodyHandlers.discarding());
        if (r.statusCode() >= 300 && r.statusCode() != 404) {
            System.out.printf("Note: could not remove the empty folder %s/%s (HTTP %d).%n", repo, path, r.statusCode());
        }
    }

    static HttpRequest.Builder request(String repo, String api, String path) {
        return HttpRequest.newBuilder(URI.create(HOST + "/" + api + repo + "/" + path)).header("Authorization", auth);
    }

    static <T> HttpResponse<T> send(HttpRequest.Builder b, HttpResponse.BodyHandler<T> handler) throws Exception {
        return http.send(b.build(), handler);
    }

    static void expect(HttpResponse<?> r, String what, int... ok) {
        for (int code : ok) if (r.statusCode() == code) return;
        String hint = r.statusCode() == 401 || r.statusCode() == 403
                ? " (the token cannot do this; publishing needs write on /" + SOURCE + "/ and /" + TARGET + "/)" : "";
        fail("Could not " + what + ": HTTP " + r.statusCode() + hint + ". Nothing was deleted unless the log says so above.");
    }

    static String env(String name) {
        String v = System.getenv(name);
        if (v == null || v.isBlank()) fail(name + " is not set.");
        return v.trim();
    }

    static void fail(String message) {
        System.out.println("::error::" + message);
        System.exit(1);
    }
}
