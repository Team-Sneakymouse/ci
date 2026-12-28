import java.io.IOException;
import java.io.OutputStream;
import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.stream.Stream;
import java.util.zip.ZipEntry;
import java.util.zip.ZipOutputStream;
import javax.tools.JavaFileObject;
import javax.tools.SimpleJavaFileObject;
import javax.tools.ToolProvider;

/**
 * Tests of {@link ClassAccess} on small jars compiled here. Usage: {@code java -cp snakeyaml.jar gradle/ClassAccessTest.java};
 * exits 0 only if every test passes.
 */
public class ClassAccessTest {
    private static Path dir;
    private static int failures;

    interface Test {
        void run() throws Exception;
    }

    public static void main(String[] args) throws Exception {
        dir = Files.createTempDirectory("class-access");
        try {
            Path shops = jar("shops.jar", Map.of("plugin.yml", "name: Shops\n"), "com.shops.Shop", "package com.shops; public class Shop extends RuntimeException { public static Shop open() { return new Shop(); } public static class Item {} public interface Listener {} public @interface Tag { Kind value(); } public enum Kind { A } }");
            Path mapApi = jar("map-api.jar", Map.of(), "com.map.Map", "package com.map; public interface Map {}");
            Path json = jar("holder.jar", Map.of("paper-plugin.yml", "name: Holder\n"),
                    "org.json.simple.JSONObject", "package org.json.simple; public class JSONObject {}",
                    "com.lib.Pool", "package com.lib; public class Pool {}",
                    "com.holder.Marker", "package com.holder; public @interface Marker {}");
            Path pool = jar("pool.jar", Map.of(), "com.lib.Pool", "package com.lib; public class Pool {}");
            Map<Path, String> classpath = new LinkedHashMap<>();
            classpath.put(shops, "com.shops:shops");
            classpath.put(mapApi, "us.dynmap:map-api");
            classpath.put(json, "com.holder:holder");
            Map<Path, String> withPool = new LinkedHashMap<>(classpath);
            withPool.put(pool, "com.lib:pool");
            String usesShop = "package me; public class Main { Object o = com.shops.Shop.open(); }";

            test("a missing declaration names the class, its plugin and the lines to add", () -> {
                ClassAccess.Result r = check(classpath, paper(""), usesShop);
                equal(List.of("""
                        Mine uses classes of Shops, which its paper-plugin.yml doesn't declare:
                          com.shops.Shop (in Main)
                        Add under dependencies.server (load: BEFORE only if startup or shutdown calls it):
                          Shops:
                            load: OMIT
                            required: false
                            join-classpath: true"""), r.violations());
            });
            test("join-classpath: false is no access; true and the default are", () -> {
                equal(List.of("""
                        Mine uses classes of Shops, which its paper-plugin.yml declares without access to its classes:
                          com.shops.Shop (in Main)
                        Set join-classpath: true for Shops under dependencies.server."""),
                        check(classpath, paper("Shops: { load: BEFORE, join-classpath: false }"), usesShop).violations());
                equal(1, check(classpath, paper("Shops: { join-classpath: \"no\" }"), usesShop).violations().size());
                equal(List.of(), check(classpath, paper("Shops: { load: OMIT, join-classpath: true }"), usesShop).violations());
                equal(List.of(), check(classpath, paper("Shops: { load: OMIT }"), usesShop).violations());
            });
            test("a dependency under bootstrap doesn't count", () -> equal(1, check(classpath,
                    Map.of("paper-plugin.yml", "name: Mine\ndependencies:\n  bootstrap:\n    Shops: { join-classpath: true }\n"), usesShop).violations().size()));
            test("a class the jar bundles is its own", () -> equal(List.of(), check(classpath, paper(""), usesShop,
                    "com.shops.Shop", "package com.shops; public class Shop { public static Shop open() { return new Shop(); } }").violations()));
            test("a library the server provides belongs to no plugin that bundles it", () -> equal(List.of(),
                    check(classpath, paper(""), "package me; public class Main { Object o = new org.json.simple.JSONObject(); }").violations()));
            test("a library that is on the classpath by itself is noted, not blamed on a plugin that bundles it", () -> {
                String usesPool = "package me; public class Main { Object o = new com.lib.Pool(); }";
                equal(1, check(classpath, paper(""), usesPool).violations().size());
                ClassAccess.Result r = check(withPool, paper(""), usesPool);
                equal(List.of(), r.violations());
                contains(r.notes().getFirst(), "Not checked: com.lib:pool (for example com.lib.Pool)");
                r = check(withPool, paper(""), "package me; public class Main { Object f(ClassLoader l) throws Exception { return l.loadClass(\"com.lib.Pool\"); } }");
                contains(r.notes().getFirst(), "Not checked: com.lib:pool (for example com.lib.Pool)");
            });
            test("an API artifact without a descriptor belongs to its plugin", () -> {
                String usesMap = "package me; public abstract class Main { abstract com.map.Map map(); }";
                contains(check(classpath, paper(""), usesMap).violations().getFirst(), "classes of dynmap");
                equal(List.of(), check(classpath, paper("dynmap: { join-classpath: true }"), usesMap).violations());
            });
            test("a jar's own descriptor beats the known names of its group, which may add a plugin with the same classes", () -> {
                Path plates = jar("plates.jar", Map.of("plugin.yml", "name: CustomNameplates\n"), "com.plates.Plate", "package com.plates; public class Plate {}");
                Path edit = jar("edit.jar", Map.of("plugin.yml", "name: WorldEdit\n"), "com.edit.Edit", "package com.edit; public class Edit {}");
                Map<Path, String> both = Map.of(plates, "net.momirealms:custom-nameplates", edit, "com.sk89q.worldedit:worldedit-bukkit");
                String usesPlate = "package me; public class Main { Object o = new com.plates.Plate(); }";
                contains(check(both, paper("CraftEngine: { load: OMIT }"), usesPlate).violations().getFirst(), "classes of CustomNameplates");
                equal(List.of(), check(both, paper("CustomNameplates: { load: OMIT }"), usesPlate).violations());
                for (String name : List.of("WorldEdit", "FastAsyncWorldEdit")) {
                    equal(List.of(), check(both, paper(name + ": { load: OMIT }"), "package me; public class Main { Object o = new com.edit.Edit(); }").violations());
                }
            });
            test("types of fields, parameters, arrays and calls count; annotations and generics don't", () -> {
                for (String body : List.of("com.shops.Shop shop;", "void f(com.shops.Shop s) {}", "void f() throws com.shops.Shop {}", "com.shops.Shop[][] f() { return null; }",
                        "Runnable r = com.shops.Shop::open;", "boolean f(Object o) { return o instanceof com.shops.Shop; }", "Object o = com.shops.Shop.Item.class;",
                        "Object o = new com.shops.Shop.Item[1];", "Object o = new com.shops.Shop.Item[1][1];", "Object o = new com.shops.Shop.Listener() {};",
                        "void f() { try { f(); } catch (com.shops.Shop e) {} }", "int f(Object o) { return switch (o) { case com.shops.Shop.Item i -> 1; default -> 2; }; }")) {
                    equal(1, check(classpath, paper(""), "package me; public class Main { " + body + " }").violations().size());
                }
                equal(List.of(), check(classpath, paper(""), "package me; @com.holder.Marker public class Main { java.util.List<com.shops.Shop> l; }").violations());
                equal(List.of(), check(classpath, paper(""), "package me; @com.shops.Shop.Tag(com.shops.Shop.Kind.A) public class Main { java.util.List<com.shops.Shop.Item> l; }").violations());
            });
            test("Class.forName with a constant name follows the same rule", () -> {
                String lookup = "package me; public class Main { static final String N = \"com.shops.Shop\"; Object f() throws Exception { return Class.forName(N); } }";
                contains(check(classpath, paper(""), lookup).violations().getFirst(), "com.shops.Shop (in Main)");
                equal(List.of(), check(classpath, paper("Shops: { join-classpath: true }"), lookup).violations());
            });
            test("lookups through a loader, and of classes nobody on the classpath holds, are only noted", () -> {
                ClassAccess.Result r = check(classpath, paper(""), "package me; public class Main { void f(ClassLoader l, String x) throws Exception {"
                        + " Class.forName(\"com.shops.Shop\", true, l); l.loadClass(\"com.shops.Shop\"); Class.forName(\"com.gone.Api\"); Class.forName(\"net.minecraft.Thing\"); Class.forName(x); } }");
                equal(List.of(), r.violations());
                equal(List.of("Looked up through a class loader, which works for an undeclared plugin only when it is that plugin's own: com.shops.Shop (in Main).",
                        "Not checked, because nothing on the compile classpath holds them: com.gone.Api (in Main)."), r.notes());
            });
            test("well-known packages have an owner without being on the classpath", () -> {
                String lookup = "package me; public class Main { Object f() throws Exception { return Class.forName(\"me.clip.placeholderapi.PlaceholderAPI\"); } }";
                contains(check(classpath, paper(""), lookup).violations().getFirst(), "classes of PlaceholderAPI");
                equal(1, check(classpath, paper("placeholderapi: { load: BEFORE }"), lookup).violations().size());
                equal(List.of(), check(classpath, paper("PlaceholderAPI: { load: BEFORE }"), lookup).violations());
            });
            test("a well-known package also tells when only a library jar without a descriptor holds the class", () -> {
                Path spells = jar("spells.jar", Map.of(), "com.nisovin.magicspells.Spell", "package com.nisovin.magicspells; public class Spell {}");
                contains(check(Map.of(spells, "com.github.x:MagicSpells"), paper(""),
                        "package me; public class Main { Object o = new com.nisovin.magicspells.Spell(); }").violations().getFirst(), "classes of MagicSpells");
            });
            test("our packages carry the plugin's name, whatever its spelling", () -> {
                for (String name : List.of("com.sneakyweather.api.WeatherApi", "com.sneakymouse.sneakyweather.WeatherApi", "ca.bungo.sneakyweather.WeatherApi", "com.danidipp.sneakyweather.WeatherApi",
                        "com.teamsneakymouse.sneakyweather.WeatherApi")) {
                    String lookup = "package me; public class Main { Object f() throws Exception { return Class.forName(\"" + name + "\"); } }";
                    contains(check(classpath, paper(""), lookup).violations().getFirst(), "classes of sneakyweather");
                    contains(check(classpath, paper("SneakyWeather: { join-classpath: false }"), lookup).violations().getFirst(), "Set join-classpath: true for SneakyWeather");
                    equal(List.of(), check(classpath, paper("SneakyWeather: { load: OMIT }"), lookup).violations());
                }
            });
            test("com.sneakyrp holds no plugin of its name", () -> {
                for (String name : List.of("com.sneakyrp.resources.Ops", "com.sneakyrp.sneakypatches.Patch")) {
                    equal(List.of(), check(classpath, paper(""), "package me; public class Main { Object f() throws Exception { return Class.forName(\"" + name + "\"); } }").violations());
                }
            });
            test("plugin.yml: found, but main() only warns; paper-plugin.yml wins when both are there", () -> {
                equal("plugin.yml", check(classpath, Map.of("plugin.yml", "name: Mine\n"), usesShop).plugin().file());
                equal(List.of(), check(classpath, Map.of("plugin.yml", "name: Mine\nsoftdepend: [Shops]\n"), usesShop).violations());
                equal(1, check(classpath, Map.of("plugin.yml", "name: Mine\nsoftdepend: [Shops]\n", "paper-plugin.yml", "name: Mine\n"), usesShop).violations().size());
                equal(0, exitCode(classpath, Map.of("plugin.yml", "name: Mine\n"), usesShop));
                equal(1, exitCode(classpath, paper(""), usesShop));
                equal(0, exitCode(classpath, paper("Shops: { join-classpath: true }"), usesShop));
            });
            test("a jar without a descriptor is no plugin", () -> equal(null, check(classpath, Map.of(), usesShop)));
        } finally {
            try (Stream<Path> files = Files.walk(dir)) {
                for (Path p : files.sorted(Comparator.reverseOrder()).toList()) Files.delete(p);
            }
        }
        System.out.println(failures == 0 ? "All passed." : failures + " failed.");
        System.exit(failures == 0 ? 0 : 1);
    }

    private static void test(String name, Test test) {
        try {
            test.run();
            System.out.println("PASS  " + name);
        } catch (Throwable e) {
            failures++;
            System.out.println("FAIL  " + name + "\n      " + e);
        }
    }

    private static Map<String, String> paper(String dependency) {
        return Map.of("paper-plugin.yml", "name: Mine\n" + (dependency.isEmpty() ? "" : "dependencies:\n  server:\n    " + dependency + "\n"));
    }

    /** {@code more}: class names and sources to bundle beside me.Main. */
    private static ClassAccess.Result check(Map<Path, String> classpath, Map<String, String> descriptors, String main, String... more) throws IOException {
        return ClassAccess.check(mine(classpath, descriptors, main, more), ClassAccess.owners(classpath));
    }

    private static int exitCode(Map<Path, String> classpath, Map<String, String> descriptors, String main) throws Exception {
        List<String> lines = new ArrayList<>(List.of("jar\t" + mine(classpath, descriptors, main)));
        classpath.forEach((path, id) -> lines.add("lib\t" + id + "\t" + path));
        Path inputs = Files.write(dir.resolve("inputs.txt"), lines);
        return new ProcessBuilder(Path.of(System.getProperty("java.home"), "bin", "java").toString(), "-cp", System.getProperty("java.class.path"),
                "gradle/ClassAccess.java", inputs.toString()).redirectErrorStream(true).redirectOutput(ProcessBuilder.Redirect.DISCARD).start().waitFor();
    }

    private static Path mine(Map<Path, String> classpath, Map<String, String> descriptors, String main, String... more) throws IOException {
        List<String> sources = new ArrayList<>(List.of("me.Main", main));
        sources.addAll(List.of(more));
        return jar("mine.jar", descriptors, classpath.keySet().stream().map(Path::toString).toList(), sources.toArray(String[]::new));
    }

    private static Path jar(String file, Map<String, String> resources, String... sources) throws IOException {
        return jar(file, resources, List.of(), sources);
    }

    private static Path jar(String file, Map<String, String> resources, List<String> classpath, String... sources) throws IOException {
        Path classes = Files.createTempDirectory(dir, "classes");
        List<JavaFileObject> units = new ArrayList<>();
        for (int i = 0; i < sources.length; i += 2) {
            String text = sources[i + 1];
            units.add(new SimpleJavaFileObject(URI.create("string:///" + sources[i].replace('.', '/') + ".java"), JavaFileObject.Kind.SOURCE) {
                @Override
                public CharSequence getCharContent(boolean ignoreEncodingErrors) {
                    return text;
                }
            });
        }
        List<String> options = List.of("-proc:none", "-d", classes.toString(), "-cp", String.join(System.getProperty("path.separator"), classpath));
        if (!ToolProvider.getSystemJavaCompiler().getTask(null, null, null, options, null, units).call()) throw new AssertionError("test source does not compile");
        Path jar = dir.resolve(file);
        try (OutputStream out = Files.newOutputStream(jar); ZipOutputStream zip = new ZipOutputStream(out); Stream<Path> files = Files.walk(classes)) {
            for (Map.Entry<String, String> r : resources.entrySet()) {
                zip.putNextEntry(new ZipEntry(r.getKey()));
                zip.write(r.getValue().getBytes(StandardCharsets.UTF_8));
            }
            for (Path p : files.filter(Files::isRegularFile).toList()) {
                zip.putNextEntry(new ZipEntry(classes.relativize(p).toString().replace('\\', '/')));
                zip.write(Files.readAllBytes(p));
            }
        }
        return jar;
    }

    private static void equal(Object expected, Object actual) {
        if (!java.util.Objects.equals(expected, actual)) throw new AssertionError("expected " + expected + "\n      but was  " + actual);
    }

    private static void contains(String text, String part) {
        if (!text.contains(part)) throw new AssertionError("'" + part + "' is not in: " + text);
    }
}
