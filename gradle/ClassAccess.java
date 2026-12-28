import java.io.IOException;
import java.lang.classfile.Attributes;
import java.lang.classfile.ClassFile;
import java.lang.classfile.ClassModel;
import java.lang.classfile.CodeElement;
import java.lang.classfile.CodeModel;
import java.lang.classfile.Instruction;
import java.lang.classfile.MethodModel;
import java.lang.classfile.constantpool.ClassEntry;
import java.lang.classfile.constantpool.MemberRefEntry;
import java.lang.classfile.constantpool.MethodTypeEntry;
import java.lang.classfile.constantpool.NameAndTypeEntry;
import java.lang.classfile.constantpool.PoolEntry;
import java.lang.classfile.instruction.ConstantInstruction;
import java.lang.classfile.instruction.ExceptionCatch;
import java.lang.classfile.instruction.InvokeDynamicInstruction;
import java.lang.classfile.instruction.InvokeInstruction;
import java.lang.classfile.instruction.NewMultiArrayInstruction;
import java.lang.classfile.instruction.NewObjectInstruction;
import java.lang.classfile.instruction.NewReferenceArrayInstruction;
import java.lang.classfile.instruction.TypeCheckInstruction;
import java.lang.constant.ClassDesc;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Collection;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeMap;
import java.util.TreeSet;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import java.util.stream.Collectors;
import java.util.zip.ZipEntry;
import java.util.zip.ZipFile;
import org.yaml.snakeyaml.Yaml;

/**
 * Checks that a built Paper plugin declares every plugin whose classes it uses. Paper gives a plugin with a
 * paper-plugin.yml the classes of another one only through {@code join-classpath: true}; without it the class is missing
 * when a player first uses the feature, or is found only because some other dependency brings it along. README.md,
 * "Class access", says what is checked. Usage: {@code java -cp snakeyaml.jar ClassAccess.java <inputs file>}, where each
 * line of the file is {@code jar<TAB><path>} (a built jar to check) or {@code lib<TAB><group:name><TAB><path>} (an entry
 * of the compile classpath). Exits 1 on an undeclared use in a plugin with a paper-plugin.yml.
 */
public final class ClassAccess {
    static final String PAPER = "paper-plugin.yml", BUKKIT = "plugin.yml";

    /** The words Paper reads as false. */
    private static final Pattern FALSE = Pattern.compile("(?i)false|no|off|n|f|0");

    /** FastAsyncWorldEdit provides the name WorldEdit, so either reaches it. */
    private static final List<String> WORLD_EDIT = List.of("WorldEdit", "FastAsyncWorldEdit");

    /**
     * The plugins that hold the classes of an artifact, by group:name or whole group: for API and split-off artifacts without
     * a plugin descriptor, and for plugins whose classes another one has too.
     */
    static final Map<String, List<String>> KNOWN = Map.ofEntries(
            Map.entry("com.sk89q.worldedit", WORLD_EDIT),
            Map.entry("com.sk89q.worldedit.worldedit-libs", WORLD_EDIT),
            Map.entry("com.fastasyncworldedit", WORLD_EDIT),
            Map.entry("com.sk89q.worldguard", List.of("WorldGuard")),
            Map.entry("com.sk89q.worldguard.worldguard-libs", List.of("WorldGuard")),
            Map.entry("com.ticxo.modelengine", List.of("ModelEngine")),
            Map.entry("de.maxhenkel.voicechat", List.of("voicechat")),
            Map.entry("net.citizensnpcs", List.of("Citizens")),
            Map.entry("net.momirealms", List.of("CraftEngine")),
            Map.entry("net.luckperms", List.of("LuckPerms")),
            Map.entry("us.dynmap", List.of("dynmap")),
            Map.entry("com.viaversion", List.of("ViaVersion")),
            Map.entry("com.github.MilkBowl:VaultAPI", List.of("Vault")),
            Map.entry("org.geysermc.floodgate", List.of("floodgate")),
            Map.entry("io.github.team-sneakymouse:sneakydb-api", List.of("SneakyDB")),
            Map.entry("io.github.team-sneakymouse:sneakyeconomy-api", List.of("SneakyEconomy")),
            Map.entry("io.github.team-sneakymouse:sneakymail-api", List.of("SneakyMail")),
            Map.entry("io.github.team-sneakymouse:sneakypocketbase-api", List.of("SneakyPocketbase")),
            Map.entry("io.github.team-sneakymouse:sneakyutils-common", List.of("SneakyUtils")),
            Map.entry("io.github.team-sneakymouse:sneakycharactermanager-common", List.of("SneakyCharacterManager")),
            Map.entry("io.github.team-sneakymouse:SneakyDiagnostics-API", List.of("SneakyDiagnostics")));

    /** The owners of well-known packages, for classes whose plugin the compile classpath doesn't tell (bundled code, reflection). */
    static final Map<String, List<String>> PACKAGES = Map.ofEntries(
            Map.entry("me/clip/placeholderapi/", List.of("PlaceholderAPI")),
            Map.entry("net/milkbowl/vault/", List.of("Vault")),
            Map.entry("com/sk89q/worldedit/", WORLD_EDIT),
            Map.entry("com/fastasyncworldedit/", WORLD_EDIT),
            Map.entry("com/sk89q/worldguard/", List.of("WorldGuard")),
            Map.entry("com/nisovin/magicspells/", List.of("MagicSpells")),
            Map.entry("io/lumine/mythic/", List.of("MythicMobs")),
            Map.entry("com/ticxo/modelengine/", List.of("ModelEngine")),
            Map.entry("de/maxhenkel/voicechat/", List.of("voicechat")),
            Map.entry("me/libraryaddict/disguise/", List.of("LibsDisguises")),
            Map.entry("net/citizensnpcs/", List.of("Citizens")),
            Map.entry("net/coreprotect/", List.of("CoreProtect")),
            Map.entry("net/luckperms/", List.of("LuckPerms")),
            Map.entry("net/momirealms/craftengine/", List.of("CraftEngine")),
            Map.entry("com/comphenix/protocol/", List.of("ProtocolLib")),
            // SneakyMobile took these plugins over and provides their names.
            Map.entry("com/sneakycalendar/", List.of("SneakyMobile", "SneakyCalendar")),
            Map.entry("net/sneakyjobboard/", List.of("SneakyMobile", "SneakyJobBoard")));

    /**
     * What a Paper 26.2 server gives every plugin: the JDK, the server, and the libraries in the server jar's
     * {@code META-INF/libraries.list} (the {@code libraries/} folder also holds what plugins download).
     * Some plugins bundle a few of them too, which doesn't make those plugins the owner.
     */
    private static final Pattern SERVER = Pattern.compile("(?:java|javax|jdk|sun|com/sun|org/w3c|org/xml|org/ietf|netscape"
            + "|org/bukkit|org/spigotmc|io/papermc/paper|com/destroystokyo/paper|co/aikar/timings|co/aikar/util|net/minecraft|com/mojang|ca/spottedleaf"
            + "|net/kyori|net/md_5/bungee|com/azure/json|com/github/luben/zstd|com/google/(?:common|gson|errorprone|j2objc|protobuf|thirdparty)|com/lmax/disruptor|com/microsoft/aad/msal4j|com/mysql|com/velocitypowered"
            + "|io/leangen/geantyref|io/netty|it/unimi/dsi|joptsimple|me/lucko/spark|net/jpountz|net/minecrell/terminalconsole"
            + "|org/apache/(?:commons/(?:codec|io|lang|lang3|logging)|http|logging|maven)|org/codehaus/plexus|org/eclipse/(?:aether|sisu)|org/intellij|org/jetbrains/annotations"
            + "|org/jline|org/joml|org/json/simple|org/jspecify|org/objectweb/asm|org/slf4j|org/sonatype/inject|org/spongepowered/configurate|org/sqlite|org/yaml/snakeyaml|oshi)/.*");

    /** A plugin's own word: its name, the names it provides, and per declared plugin whether its classes are joined. */
    record Descriptor(String file, String name, List<String> provides, Map<String, Boolean> declared) {
        /** Whether the class comes from this plugin or from one whose classes it joins. */
        boolean reaches(Holder holder) {
            return holder.names(name) || declared.entrySet().stream().anyMatch(d -> d.getValue() && holder.names(d.getKey()));
        }
    }

    /** An artifact of the compile classpath: the names of its plugin (any of them will do), or none for a library. */
    record Owner(String artifact, List<String> plugins) {}

    /**
     * Where a class comes from: the names of its plugin (any of them will do), or else the library, or neither when unknown.
     * A {@code guessed} name is the one in the package, whose spelling can differ from the plugin's.
     */
    record Holder(List<String> plugins, boolean guessed, String library) {
        boolean names(String plugin) {
            return plugins.stream().anyMatch(p -> guessed ? p.equalsIgnoreCase(plugin) : p.equals(plugin));
        }
    }

    /** The classes a jar uses, each with one of the classes that use it. */
    record Uses(Map<String, String> typed, Map<String, String> byName, Map<String, String> byLoader) {}

    /** {@code violations} fail the build of a paper-plugin.yml plugin; {@code notes} never do. */
    record Result(Descriptor plugin, List<String> violations, List<String> notes) {}

    public static void main(String[] args) throws IOException {
        List<Path> jars = new ArrayList<>();
        Map<Path, String> libraries = new LinkedHashMap<>();
        for (String line : Files.readAllLines(Path.of(args[0]))) {
            String[] parts = line.split("\t");
            if (parts[0].equals("jar")) jars.add(Path.of(parts[1]));
            else libraries.put(Path.of(parts[2]), parts[1]);
        }
        boolean failed = false;
        Map<String, List<Owner>> owners = owners(libraries);
        for (Path jar : jars) {
            Result result = check(jar, owners);
            if (result == null) continue;
            boolean binding = result.plugin().file().equals(PAPER);
            for (String v : result.violations()) annotate(binding ? "error" : "warning", v);
            for (String n : result.notes()) annotate("notice", n);
            if (result.violations().isEmpty()) System.out.println("Class access of " + jar.getFileName() + ": ok.");
            else if (!binding) System.out.println("Not binding: a plugin.yml plugin sees every plugin's classes. It becomes binding with a paper-plugin.yml.");
            failed |= binding && !result.violations().isEmpty();
        }
        if (failed) System.exit(1);
    }

    private static void annotate(String level, String message) {
        System.out.println(message.indent(2).stripTrailing());
        if ("true".equals(System.getenv("GITHUB_ACTIONS"))) {
            System.out.println("::" + level + " title=Class access::" + message.replace("%", "%25").replace("\r", "%0D").replace("\n", "%0A"));
        }
    }

    /** Null when the jar is no plugin. */
    static Result check(Path jar, Map<String, List<Owner>> owners) throws IOException {
        Descriptor plugin;
        Set<String> own;
        Uses uses;
        try (ZipFile zip = new ZipFile(jar.toFile())) {
            plugin = descriptor(zip);
            if (plugin == null) return null;
            own = classes(zip);
            uses = uses(zip);
        }
        for (Map<String, String> used : List.of(uses.typed(), uses.byName(), uses.byLoader())) {
            used.keySet().removeIf(name -> own.contains(name) || SERVER.matcher(name).matches());
        }
        Map<Holder, Map<String, String>> undeclared = new LinkedHashMap<>();
        Map<String, String> unknown = new TreeMap<>(), byLoader = new TreeMap<>(), libraries = new TreeMap<>();
        List<String> notes = new ArrayList<>();
        Map<String, String> needed = new TreeMap<>(uses.byName());
        needed.putAll(uses.typed());
        needed.forEach((name, user) -> {
            Holder holder = holder(name, owners.getOrDefault(name, List.of()));
            if (holder.library() != null) libraries.putIfAbsent(holder.library(), name);
            else if (holder.plugins().isEmpty()) unknown.put(name, user);
            else if (!plugin.reaches(holder)) undeclared.computeIfAbsent(holder, n -> new TreeMap<>()).putIfAbsent(name, user);
        });
        uses.byLoader().forEach((name, user) -> {
            Holder holder = holder(name, owners.getOrDefault(name, List.of()));
            if (holder.library() != null) libraries.putIfAbsent(holder.library(), name);
            else if (!plugin.reaches(holder)) byLoader.put(name, user);
        });
        List<String> violations = undeclared.entrySet().stream().map(e -> violation(plugin, e.getKey(), e.getValue())).toList();
        libraries.forEach((artifact, name) -> notes.add("Not checked: " + artifact + " (for example " + dots(name)
                + ") is neither bundled nor known to belong to a plugin. If a plugin holds its classes, add it to KNOWN in ci's gradle/ClassAccess.java."));
        if (!byLoader.isEmpty()) {
            notes.add("Looked up through a class loader, which works for an undeclared plugin only when it is that plugin's own: " + listed(byLoader));
        }
        if (!unknown.isEmpty()) {
            notes.add("Not checked, because nothing on the compile classpath holds them: " + listed(unknown));
        }
        return new Result(plugin, violations, notes);
    }

    /**
     * Our packages carry the plugin's name: {@code com.sneakyweather.api}, {@code com.sneakymouse.sneakyracials},
     * {@code com.danidipp.sneakymail}. {@code com.sneakyrp} holds what isn't a plugin of its name.
     */
    private static final Pattern OURS = Pattern.compile("(?!.*\\bsneakyrp/)(?:[a-z]+/){1,3}?((?!sneakymouse/)sneaky[a-z0-9]+)/.*");

    private static Holder holder(String name, List<Owner> owners) {
        List<String> plugins = owners.stream().flatMap(o -> o.plugins().stream()).distinct().toList();
        String library = owners.stream().filter(o -> o.plugins().isEmpty()).map(Owner::artifact).findFirst().orElse(null);
        if (!plugins.isEmpty() && library == null) return new Holder(plugins, false, null);
        // Nothing on the classpath says which plugin it is, but its package may.
        for (Map.Entry<String, List<String>> known : PACKAGES.entrySet()) if (name.startsWith(known.getKey())) return new Holder(known.getValue(), false, null);
        if (library != null) return new Holder(List.of(), false, library);
        Matcher ours = OURS.matcher(name);
        return ours.matches() ? new Holder(List.of(ours.group(1)), true, null) : new Holder(List.of(), false, null);
    }

    private static String listed(Map<String, String> classes) {
        return classes.entrySet().stream().limit(5).map(e -> dots(e.getKey()) + " (in " + e.getValue() + ")").collect(Collectors.joining(", "))
                + (classes.size() > 5 ? " and " + (classes.size() - 5) + " more" : "") + ".";
    }

    private static String violation(Descriptor plugin, Holder holder, Map<String, String> classes) {
        List<String> owners = holder.plugins();
        String declared = plugin.declared().keySet().stream().filter(holder::names).findFirst().orElse(null);
        String owner = declared != null ? declared : owners.getFirst();
        StringBuilder text = new StringBuilder(plugin.name() + " uses classes of " + String.join(" or ", owners)
                + (declared != null ? ", which its " + plugin.file() + " declares without access to its classes" : ", which its " + plugin.file() + " doesn't declare") + ":\n");
        classes.entrySet().stream().limit(5).forEach(e -> text.append("  ").append(dots(e.getKey())).append(" (in ").append(e.getValue()).append(")\n"));
        if (classes.size() > 5) text.append("  and ").append(classes.size() - 5).append(" more\n");
        if (holder.guessed() && declared == null) text.append("(The name is from the package: write it as the plugin does.)\n");
        if (plugin.file().equals(BUKKIT)) return text.append("Add ").append(owner).append(" to softdepend.").toString();
        if (declared != null) return text.append("Set join-classpath: true for ").append(owner).append(" under dependencies.server.").toString();
        return text.append("Add under dependencies.server (load: BEFORE only if startup or shutdown calls it):\n  ").append(owner)
                .append(":\n    load: OMIT\n    required: false\n    join-classpath: true").toString();
    }

    // ---- The compile classpath

    static Map<String, List<Owner>> owners(Map<Path, String> libraries) throws IOException {
        Map<String, List<Owner>> owners = new TreeMap<>();
        for (Map.Entry<Path, String> library : libraries.entrySet()) {
            // A folder is another project of this build: its classes are ours to bundle.
            if (!Files.isRegularFile(library.getKey()) || !library.getKey().toString().endsWith(".jar")) continue;
            try (ZipFile zip = new ZipFile(library.getKey().toFile())) {
                Owner owner = new Owner(library.getValue(), plugins(library.getValue(), descriptor(zip)));
                for (String name : classes(zip)) owners.computeIfAbsent(name, n -> new ArrayList<>()).add(owner);
            }
        }
        return owners;
    }

    private static List<String> plugins(String artifact, Descriptor descriptor) {
        List<String> known = KNOWN.getOrDefault(artifact, KNOWN.getOrDefault(artifact.split(":")[0], List.of()));
        // A jar's own descriptor counts, but the known names may add another plugin with the same classes (WorldEdit).
        if (descriptor == null || known.contains(descriptor.name())) return known;
        List<String> names = new ArrayList<>(List.of(descriptor.name()));
        names.addAll(descriptor.provides());
        return names;
    }

    // ---- Jars

    /** The jar's descriptor, the one Paper would use; null when it has none. */
    static Descriptor descriptor(ZipFile zip) throws IOException {
        for (String file : List.of(PAPER, BUKKIT)) {
            ZipEntry entry = zip.getEntry(file);
            if (entry == null) continue;
            Map<?, ?> yaml = new Yaml().load(new String(zip.getInputStream(entry).readAllBytes(), StandardCharsets.UTF_8));
            Map<String, Boolean> declared = new LinkedHashMap<>();
            if (file.equals(PAPER)) {
                if (yaml.get("dependencies") instanceof Map<?, ?> all && all.get("server") instanceof Map<?, ?> server) {
                    server.forEach((name, settings) -> declared.put(String.valueOf(name),
                            !(settings instanceof Map<?, ?> s) || !FALSE.matcher(String.valueOf(s.get("join-classpath"))).matches()));
                }
            } else {
                for (String key : List.of("depend", "softdepend")) for (String name : strings(yaml.get(key))) declared.put(name, true);
            }
            return new Descriptor(file, String.valueOf(yaml.get("name")), yaml.get("provides") instanceof String one ? List.of(one) : strings(yaml.get("provides")), declared);
        }
        return null;
    }

    private static List<String> strings(Object value) {
        return value instanceof Collection<?> c ? c.stream().map(String::valueOf).toList() : List.of();
    }

    /** The classes in a jar, as {@code com/example/Thing}. */
    private static Set<String> classes(ZipFile zip) {
        return zip.stream().map(ZipEntry::getName).filter(n -> n.endsWith(".class") && !n.startsWith("META-INF/"))
                .map(n -> n.substring(0, n.length() - ".class".length())).collect(Collectors.toCollection(LinkedHashSet::new));
    }

    // ---- Uses

    static Uses uses(ZipFile zip) throws IOException {
        Uses uses = new Uses(new TreeMap<>(), new TreeMap<>(), new TreeMap<>());
        for (String name : new TreeSet<>(classes(zip))) {
            // The bundled Kotlin library needs nothing from a plugin, but looks up classes of other platforms by name.
            if (name.startsWith("kotlin/") || name.startsWith("kotlinx/")) continue;
            ClassModel model = ClassFile.of().parse(zip.getInputStream(zip.getEntry(name + ".class")).readAllBytes());
            String user = name.substring(name.lastIndexOf('/') + 1);
            // What the JVM resolves: supertypes, the owner and types of every member the class has or calls, and the classes
            // its code names. Annotations and generic signatures are left out, because a missing class there does no harm;
            // so class constants aren't taken from the pool, where nested classes of both are listed too.
            model.superclass().ifPresent(c -> add(uses.typed(), c, user));
            model.interfaces().forEach(c -> add(uses.typed(), c, user));
            for (PoolEntry entry : model.constantPool()) {
                switch (entry) {
                    case MemberRefEntry m -> add(uses.typed(), m.owner(), user);
                    case NameAndTypeEntry t -> add(uses.typed(), t.type().stringValue(), user);
                    case MethodTypeEntry t -> add(uses.typed(), t.descriptor().stringValue(), user);
                    default -> {}
                }
            }
            model.fields().forEach(f -> add(uses.typed(), f.fieldType().stringValue(), user));
            for (MethodModel method : model.methods()) {
                add(uses.typed(), method.methodType().stringValue(), user);
                method.findAttribute(Attributes.exceptions()).ifPresent(e -> e.exceptions().forEach(c -> add(uses.typed(), c, user)));
                method.code().ifPresent(code -> {
                    code.forEach(element -> addNamed(element, uses.typed(), user));
                    lookups(code, user, uses);
                });
            }
        }
        return uses;
    }

    /** The classes an instruction or catch clause names itself. */
    private static void addNamed(CodeElement element, Map<String, String> uses, String user) {
        switch (element) {
            case TypeCheckInstruction i -> add(uses, i.type(), user);
            case NewObjectInstruction i -> add(uses, i.className(), user);
            case NewReferenceArrayInstruction i -> add(uses, i.componentType(), user);
            case NewMultiArrayInstruction i -> add(uses, i.arrayType(), user);
            case ExceptionCatch c -> c.catchType().ifPresent(type -> add(uses, type, user));
            case ConstantInstruction i when i.constantValue() instanceof ClassDesc c -> add(uses, c.descriptorString(), user);
            // A switch over types names them here.
            case InvokeDynamicInstruction i -> i.bootstrapArgs().forEach(a -> {
                if (a instanceof ClassDesc c) add(uses, c.descriptorString(), user);
            });
            default -> {}
        }
    }

    private static void add(Map<String, String> uses, ClassEntry type, String user) {
        add(uses, type.asInternalName().startsWith("[") ? type.asInternalName() : "L" + type.asInternalName() + ";", user);
    }

    private static final Pattern TYPE = Pattern.compile("L([^;]+);");

    private static void add(Map<String, String> uses, String descriptor, String user) {
        Matcher type = TYPE.matcher(descriptor);
        while (type.find()) uses.putIfAbsent(type.group(1), user);
    }

    /** {@code Class.forName("...")} finds what a typed use finds; with a loader, or as {@code loadClass("...")}, it depends on the loader. */
    private static void lookups(CodeModel code, String user, Uses uses) {
        String constant = null;
        int since = 0;
        for (CodeElement element : code) {
            if (!(element instanceof Instruction)) continue;
            since++;
            if (element instanceof ConstantInstruction c && c.constantValue() instanceof String text) {
                constant = text;
                since = 0;
            } else if (constant != null && element instanceof InvokeInstruction call) {
                String target = call.owner().asInternalName() + "." + call.name().stringValue() + call.type().stringValue();
                Map<String, String> found = target.equals("java/lang/Class.forName(Ljava/lang/String;)Ljava/lang/Class;") && since == 1 ? uses.byName()
                        : target.startsWith("java/lang/Class.forName(Ljava/lang/String;Z") && since <= 8
                        || target.endsWith(".loadClass(Ljava/lang/String;)Ljava/lang/Class;") && since == 1 ? uses.byLoader() : null;
                if (found == null) continue;
                if (constant.matches("[\\w$]+(\\.[\\w$]+)+")) found.putIfAbsent(constant.replace('.', '/'), user);
                constant = null;
            }
        }
    }

    private static String dots(String name) {
        return name.replace('/', '.');
    }
}
