package dragonbackup.legacy;

import org.objectweb.asm.ClassReader;
import org.objectweb.asm.ClassVisitor;
import org.objectweb.asm.ClassWriter;
import org.objectweb.asm.MethodVisitor;
import org.objectweb.asm.Opcodes;

import java.io.BufferedReader;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.InputStreamReader;
import java.io.Writer;
import java.net.HttpURLConnection;
import java.net.URL;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.security.MessageDigest;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import java.util.zip.ZipEntry;
import java.util.zip.ZipFile;
import java.util.zip.ZipInputStream;
import java.util.zip.ZipOutputStream;

/**
 * Build steps for the Forge 1.5.2 / 1.6.4 mods, which have no maintained Gradle plugin.
 *
 * <p>Minecraft and Forge ship with obfuscated ("notch") names and FML renames them to SRG
 * names (func_12345_a) when the game starts. The mod is written against readable MCP names:
 * <ol>
 *   <li>{@link #prepare} downloads the vanilla client jar (from Mojang) and Forge's universal
 *       and source archives (from Forge's Maven), verifying SHA-1s, merges Forge over
 *       vanilla, and remaps the result notch to MCP with the mappings in Forge's source
 *       archive (joined.srg, packages.csv, methods.csv, fields.csv);</li>
 *   <li>the mod compiles against that jar;</li>
 *   <li>the compiled classes are remapped MCP to SRG ({@code mcp2srg.srg}) and turned into
 *       Java 7 class files ({@link #toJava7}), because these FML versions read mod classes
 *       with ASM 4, which rejects Java 8 class files.</li>
 * </ol>
 */
public final class LegacyForge {
    private static final String MOJANG_MANIFEST = "https://piston-meta.mojang.com/mc/game/version_manifest_v2.json";
    private static final String FORGE_MAVEN = "https://maven.minecraftforge.net/net/minecraftforge/forge/";

    private LegacyForge() {
    }

    // ------------------------------------------------------------------------------
    // Downloads
    // ------------------------------------------------------------------------------

    static byte[] get(String url) throws IOException {
        for (int redirects = 0; redirects < 5; redirects++) {
            HttpURLConnection c = (HttpURLConnection) new URL(url).openConnection();
            c.setRequestProperty("User-Agent", "dragonbackup-build");
            c.setInstanceFollowRedirects(false);
            int code = c.getResponseCode();
            if (code >= 300 && code < 400 && c.getHeaderField("Location") != null) {
                url = new URL(new URL(url), c.getHeaderField("Location")).toString();
                continue;
            }
            if (code != 200) {
                throw new IOException("HTTP " + code + " for " + url);
            }
            try (InputStream in = c.getInputStream()) {
                return readAll(in);
            }
        }
        throw new IOException("Too many redirects for " + url);
    }

    static Path download(String url, Path dest, String sha1) throws IOException {
        if (Files.exists(dest) && (sha1 == null || sha1.equals(sha1(Files.readAllBytes(dest))))) {
            return dest;
        }
        byte[] data = get(url);
        if (sha1 != null && !sha1.equals(sha1(data))) {
            throw new IOException("SHA-1 mismatch for " + url);
        }
        Files.createDirectories(dest.getParent());
        Path tmp = dest.resolveSibling(dest.getFileName() + ".part");
        Files.write(tmp, data);
        Files.move(tmp, dest, StandardCopyOption.REPLACE_EXISTING);
        return dest;
    }

    /** A Forge Maven artifact, verified against the .sha1 file published next to it. */
    static Path forgeArtifact(String forgeVersion, String classifier, String ext, Path dir) throws IOException {
        String name = "forge-" + forgeVersion + "-" + classifier + "." + ext;
        String url = FORGE_MAVEN + forgeVersion + "/" + name;
        Path dest = dir.resolve(name);
        if (Files.exists(dest)) {
            return dest;
        }
        String sha1 = new String(get(url + ".sha1"), StandardCharsets.US_ASCII).trim().split("\\s+")[0];
        return download(url, dest, sha1);
    }

    /** The vanilla client jar, verified against Mojang's version metadata. */
    @SuppressWarnings("unchecked")
    static Path vanillaClient(String mcVersion, Path dir) throws IOException {
        Path dest = dir.resolve("minecraft-" + mcVersion + "-client.jar");
        Map<String, Object> manifest = (Map<String, Object>) new groovy.json.JsonSlurper().parse(get(MOJANG_MANIFEST));
        for (Object v : (List<Object>) manifest.get("versions")) {
            Map<String, Object> entry = (Map<String, Object>) v;
            if (mcVersion.equals(entry.get("id"))) {
                Map<String, Object> info = (Map<String, Object>) new groovy.json.JsonSlurper().parse(get((String) entry.get("url")));
                Map<String, Object> client = (Map<String, Object>) ((Map<String, Object>) info.get("downloads")).get("client");
                return download((String) client.get("url"), dest, (String) client.get("sha1"));
            }
        }
        throw new IOException("Minecraft " + mcVersion + " is not in Mojang's version manifest");
    }

    // ------------------------------------------------------------------------------
    // Preparing the MCP-named jar to compile against
    // ------------------------------------------------------------------------------

    /**
     * Downloads and remaps everything; writes {@code minecraft-mcp.jar}, {@code mcp2srg.srg}
     * and the inputs into {@code work}. specialSource is the SpecialSource jar.
     */
    public static void prepare(String mcVersion, String forgeVersion, String universalExt, Path work, Path cache,
                               List<Path> specialSource) throws Exception {
        Files.createDirectories(work);
        Path client = vanillaClient(mcVersion, cache);
        Path universal = forgeArtifact(forgeVersion, "universal", universalExt, cache);
        Path src = forgeArtifact(forgeVersion, "src", "zip", cache);

        Map<String, byte[]> conf = new HashMap<>();
        try (ZipFile zip = new ZipFile(src.toFile())) {
            for (String name : new String[]{"joined.srg", "packages.csv", "methods.csv", "fields.csv"}) {
                ZipEntry e = zip.getEntry("forge/fml/conf/" + name);
                if (e == null) {
                    throw new IOException("forge/fml/conf/" + name + " missing from " + src);
                }
                try (InputStream in = zip.getInputStream(e)) {
                    conf.put(name, readAll(in));
                }
            }
        }
        Path notch2mcp = work.resolve("notch2mcp.srg");
        Path mcp2srg = work.resolve("mcp2srg.srg");
        writeMappings(conf, notch2mcp, mcp2srg);

        Path merged = work.resolve("minecraft-notch.jar");
        mergeJars(merged, universal, client);
        Path out = work.resolve("minecraft-mcp.jar");
        specialSource(specialSource, null, "-i", merged.toString(), "-o", out.toString(), "-m", notch2mcp.toString());
    }

    /** Forge's archive first (its patched classes win), then vanilla; no signatures or binary patches. */
    static void mergeJars(Path out, Path... inputs) throws IOException {
        Set<String> seen = new HashSet<>();
        try (ZipOutputStream zout = new ZipOutputStream(Files.newOutputStream(out))) {
            for (Path in : inputs) {
                try (ZipInputStream zin = new ZipInputStream(Files.newInputStream(in))) {
                    for (ZipEntry e; (e = zin.getNextEntry()) != null; ) {
                        String name = e.getName();
                        if (e.isDirectory() || name.startsWith("META-INF/") || !name.endsWith(".class") || !seen.add(name)) {
                            continue;
                        }
                        zout.putNextEntry(new ZipEntry(name));
                        zout.write(readAll(zin));
                        zout.closeEntry();
                    }
                }
            }
        }
    }

    /**
     * notch to MCP for compiling, and MCP to SRG for the compiled mod. joined.srg maps
     * notch names to SRG names with every class in net/minecraft/src; packages.csv moves
     * classes into the packages FML and Forge use; methods/fields.csv give MCP names.
     */
    static void writeMappings(Map<String, byte[]> conf, Path notch2mcp, Path mcp2srg) throws IOException {
        Map<String, String> packages = new HashMap<>();
        for (String[] row : csv(conf.get("packages.csv"))) {
            packages.put(row[0], row[1]);
        }
        Map<String, String> names = new HashMap<>();
        for (String[] row : csv(conf.get("methods.csv"))) {
            names.put(row[0], row[1]);
        }
        for (String[] row : csv(conf.get("fields.csv"))) {
            names.put(row[0], row[1]);
        }
        try (Writer toMcp = Files.newBufferedWriter(notch2mcp, StandardCharsets.UTF_8);
             Writer toSrg = Files.newBufferedWriter(mcp2srg, StandardCharsets.UTF_8)) {
            for (String line : new String(conf.get("joined.srg"), StandardCharsets.UTF_8).split("\r?\n")) {
                String[] p = line.trim().split(" ");
                if (p.length < 3) {
                    continue;
                }
                switch (p[0]) {
                    case "PK:":
                        break;  // packages come from packages.csv
                    case "CL:":
                        toMcp.write("CL: " + p[1] + " " + cls(p[2], packages) + "\n");
                        break;
                    case "FD:": {
                        String owner = cls(owner(p[2]), packages);
                        String srg = member(p[2]);
                        String mcp = names.getOrDefault(srg, srg);
                        toMcp.write("FD: " + p[1] + " " + owner + "/" + mcp + "\n");
                        if (!mcp.equals(srg)) {
                            toSrg.write("FD: " + owner + "/" + mcp + " " + owner + "/" + srg + "\n");
                        }
                        break;
                    }
                    case "MD:": {
                        String owner = cls(owner(p[3]), packages);
                        String srg = member(p[3]);
                        String mcp = names.getOrDefault(srg, srg);
                        String desc = desc(p[4], packages);
                        toMcp.write("MD: " + p[1] + " " + p[2] + " " + owner + "/" + mcp + " " + desc + "\n");
                        if (!mcp.equals(srg)) {
                            toSrg.write("MD: " + owner + "/" + mcp + " " + desc + " " + owner + "/" + srg + " " + desc + "\n");
                        }
                        break;
                    }
                    default:
                        break;
                }
            }
        }
    }

    private static final Pattern CLASS_IN_DESC = Pattern.compile("L([^;]+);");

    private static String owner(String full) {
        return full.substring(0, full.lastIndexOf('/'));
    }

    private static String member(String full) {
        return full.substring(full.lastIndexOf('/') + 1);
    }

    /** net/minecraft/src/Foo$Bar to its package from packages.csv. */
    static String cls(String name, Map<String, String> packages) {
        if (!name.startsWith("net/minecraft/src/")) {
            return name;
        }
        String simple = name.substring("net/minecraft/src/".length());
        String outer = simple.contains("$") ? simple.substring(0, simple.indexOf('$')) : simple;
        String pkg = packages.get(outer);
        return pkg == null ? name : pkg + "/" + simple;
    }

    static String desc(String desc, Map<String, String> packages) {
        Matcher m = CLASS_IN_DESC.matcher(desc);
        StringBuffer sb = new StringBuffer();
        while (m.find()) {
            m.appendReplacement(sb, Matcher.quoteReplacement("L" + cls(m.group(1), packages) + ";"));
        }
        m.appendTail(sb);
        return sb.toString();
    }

    private static List<String[]> csv(byte[] data) throws IOException {
        List<String[]> rows = new ArrayList<>();
        try (BufferedReader r = new BufferedReader(new InputStreamReader(new java.io.ByteArrayInputStream(data), StandardCharsets.UTF_8))) {
            r.readLine();  // header
            for (String line; (line = r.readLine()) != null; ) {
                String[] cols = line.split(",", 3);
                if (cols.length >= 2) {
                    rows.add(new String[]{cols[0].trim(), cols[1].trim()});
                }
            }
        }
        return rows;
    }

    // ------------------------------------------------------------------------------
    // Reobfuscation and class files
    // ------------------------------------------------------------------------------

    /**
     * Remaps the compiled mod MCP to SRG. Classes named in relocations (e.g. a shaded Gson)
     * are renamed too. minecraftMcp is on SpecialSource's class path so inherited members
     * (a method of MinecraftServer called through a subclass) are found.
     */
    public static void reobfuscate(List<Path> specialSource, Path minecraftMcp, Path mcp2srg, Map<String, String> relocations,
                                   Path in, Path out, Path work) throws Exception {
        Path mapping = mcp2srg;
        if (!relocations.isEmpty()) {
            mapping = work.resolve("reobf.srg");
            StringBuilder sb = new StringBuilder(new String(Files.readAllBytes(mcp2srg), StandardCharsets.UTF_8));
            try (ZipFile zip = new ZipFile(in.toFile())) {
                for (ZipEntry e : java.util.Collections.list(zip.entries())) {
                    String name = e.getName();
                    if (!name.endsWith(".class")) {
                        continue;
                    }
                    String cls = name.substring(0, name.length() - 6);
                    for (Map.Entry<String, String> r : relocations.entrySet()) {
                        if (cls.startsWith(r.getKey())) {
                            sb.append("CL: ").append(cls).append(' ').append(r.getValue()).append(cls.substring(r.getKey().length())).append('\n');
                        }
                    }
                }
            }
            Files.write(mapping, sb.toString().getBytes(StandardCharsets.UTF_8));
        }
        specialSource(specialSource, minecraftMcp, "--live", "-i", in.toString(), "-o", out.toString(), "-m", mapping.toString());
    }

    private static void specialSource(List<Path> specialSource, Path extraClasspath, String... args) throws Exception {
        List<String> cmd = new ArrayList<>();
        cmd.add(Path.of(System.getProperty("java.home"), "bin", "java").toString());
        cmd.add("-cp");
        StringBuilder cp = new StringBuilder();
        for (Path p : specialSource) {
            cp.append(cp.length() == 0 ? "" : java.io.File.pathSeparator).append(p);
        }
        if (extraClasspath != null) {
            cp.append(java.io.File.pathSeparator).append(extraClasspath);
        }
        cmd.add(cp.toString());
        cmd.add("net.md_5.specialsource.SpecialSource");
        java.util.Collections.addAll(cmd, args);
        Process p = new ProcessBuilder(cmd).redirectErrorStream(true).start();
        String output = new String(readAll(p.getInputStream()), StandardCharsets.UTF_8);
        if (p.waitFor() != 0) {
            throw new IOException("SpecialSource failed:\n" + output);
        }
    }

    /**
     * Copies a jar, turning Java 8 class files into Java 7 ones. The JVM accepts lambdas
     * (invokedynamic) in Java 7 class files; what Java 7 class files cannot hold are
     * interface methods with bodies, so those fail the build.
     */
    public static void toJava7(Path in, Path out) throws IOException {
        try (ZipInputStream zin = new ZipInputStream(Files.newInputStream(in));
             ZipOutputStream zout = new ZipOutputStream(Files.newOutputStream(out))) {
            for (ZipEntry e; (e = zin.getNextEntry()) != null; ) {
                if (e.isDirectory()) {
                    continue;
                }
                byte[] data = readAll(zin);
                if (e.getName().endsWith(".class")) {
                    data = classToJava7(e.getName(), data);
                }
                zout.putNextEntry(new ZipEntry(e.getName()));
                zout.write(data);
                zout.closeEntry();
            }
        }
    }

    static byte[] classToJava7(String name, byte[] data) {
        int major = ((data[6] & 0xFF) << 8) | (data[7] & 0xFF);
        if (major <= Opcodes.V1_7) {
            return data;
        }
        if (major > Opcodes.V1_8) {
            throw new IllegalStateException(name + " is newer than a Java 8 class file");
        }
        ClassReader reader = new ClassReader(data);
        ClassWriter writer = new ClassWriter(reader, 0);
        reader.accept(new ClassVisitor(Opcodes.ASM9, writer) {
            private boolean isInterface;

            @Override
            public void visit(int version, int access, String cls, String signature, String superName, String[] interfaces) {
                isInterface = (access & Opcodes.ACC_INTERFACE) != 0;
                super.visit(Opcodes.V1_7, access, cls, signature, superName, interfaces);
            }

            @Override
            public MethodVisitor visitMethod(int access, String method, String desc, String signature, String[] exceptions) {
                if (isInterface && (access & Opcodes.ACC_ABSTRACT) == 0 && !method.equals("<clinit>")) {
                    throw new IllegalStateException(name + ": interface method " + method
                            + " has a body, which Java 7 class files cannot hold (make it abstract)");
                }
                return super.visitMethod(access, method, desc, signature, exceptions);
            }
        }, 0);
        return writer.toByteArray();
    }

    // ------------------------------------------------------------------------------

    static byte[] readAll(InputStream in) throws IOException {
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        byte[] buf = new byte[65536];
        for (int n; (n = in.read(buf)) > 0; ) {
            out.write(buf, 0, n);
        }
        return out.toByteArray();
    }

    static String sha1(byte[] data) {
        try {
            StringBuilder sb = new StringBuilder();
            for (byte b : MessageDigest.getInstance("SHA-1").digest(data)) {
                sb.append(String.format("%02x", b));
            }
            return sb.toString();
        } catch (java.security.NoSuchAlgorithmException e) {
            throw new IllegalStateException(e);
        }
    }
}
