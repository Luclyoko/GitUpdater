package fr.luclyoko.gitupdater;

import java.io.*;
import java.lang.instrument.ClassDefinition;
import java.lang.instrument.Instrumentation;
import java.security.CodeSource;
import java.util.*;
import java.util.jar.Attributes;
import java.util.jar.JarOutputStream;
import java.util.jar.Manifest;
import java.util.zip.ZipEntry;
import java.util.zip.ZipFile;

/**
 * Redéfinition à chaud ({@link Instrumentation#redefineClasses}) des classes d'un jar déjà chargé :
 * les objets et champs statiques sont conservés, seul le corps des méthodes change. Sans Bukkit.
 */
final class Hotswap {

    static final String AGENT = "fr.luclyoko.gitupdater.agent.HotswapAgent";

    private Hotswap() {
    }

    static final class Result {
        /** Raisons de refus : si non vide, rien n'a été redéfini. */
        final List<String> refused = new ArrayList<>();
        /** Classes modifiées laissées de côté, avec la raison. */
        final List<String> skipped = new ArrayList<>();
        int redefined;
        int unchanged;
    }

    /** Écrit le jar de l'agent (sa seule classe + manifest), à passer en {@code -javaagent:}. */
    static void writeAgentJar(File target) throws IOException {
        if (target.isFile()) {
            return;
        }
        target.getAbsoluteFile().getParentFile().mkdirs();
        Manifest manifest = new Manifest();
        Attributes a = manifest.getMainAttributes();
        a.put(Attributes.Name.MANIFEST_VERSION, "1.0");
        a.putValue("Premain-Class", AGENT);
        a.putValue("Agent-Class", AGENT);
        a.putValue("Can-Redefine-Classes", "true");
        String entry = AGENT.replace('.', '/') + ".class";
        try (InputStream in = Hotswap.class.getResourceAsStream("/" + entry);
             JarOutputStream out = new JarOutputStream(new FileOutputStream(target), manifest)) {
            out.putNextEntry(new ZipEntry(entry));
            out.write(readAll(in));
        }
    }

    /** L'Instrumentation de l'agent, lue dans le classloader système, ou null si le serveur est lancé sans l'agent. */
    static Instrumentation instrumentation() {
        try {
            return (Instrumentation) ClassLoader.getSystemClassLoader().loadClass(AGENT).getField("inst").get(null);
        } catch (ReflectiveOperationException | LinkageError e) {
            return null;
        }
    }

    /**
     * Redéfinit, en un seul appel (tout ou rien), les classes de {@code running} qui diffèrent dans {@code newJar}.
     *
     * @param running    bytecode en mémoire par nom de classe (lu dans le jar chargé), mis à jour pour les classes redéfinies
     * @param runningJar le jar d'où le serveur a chargé ces classes
     */
    static Result swap(Instrumentation inst, Map<String, byte[]> running, File runningJar, File newJar) throws IOException {
        Map<String, byte[]> oldClasses = running;
        Map<String, byte[]> newClasses = read(newJar);
        Result r = new Result();

        // Le classloader garde l'ancien jar ouvert : il ne verra jamais une classe nouvelle
        for (String name : newClasses.keySet()) {
            if (!oldClasses.containsKey(name)) {
                r.refused.add("classe " + name + " ajoutée");
            }
        }
        Map<String, byte[]> changed = new TreeMap<>();
        for (Map.Entry<String, byte[]> e : oldClasses.entrySet()) {
            byte[] now = newClasses.get(e.getKey());
            if (now == null) {
                continue; // supprimée : le nouveau code ne s'en sert plus
            }
            if (Arrays.equals(e.getValue(), now)) {
                r.unchanged++;
            } else {
                changed.put(e.getKey(), now);
                r.refused.addAll(diff(e.getKey(), e.getValue(), now));
            }
        }
        if (!r.refused.isEmpty() || changed.isEmpty()) {
            return r;
        }

        // Classes chargées depuis ce jar, quel que soit leur classloader (plugin, module...)
        File jar = runningJar.getCanonicalFile();
        ClassLoader loader = null;
        Map<String, Class<?>> targets = new TreeMap<>();
        for (Class<?> c : inst.getAllLoadedClasses()) {
            if (oldClasses.containsKey(c.getName()) && from(c, jar)) {
                loader = c.getClassLoader();
                if (changed.containsKey(c.getName())) {
                    targets.put(c.getName(), c);
                }
            }
        }
        if (loader == null) {
            r.refused.add("aucune classe de " + runningJar.getName() + " n'est chargée par le serveur");
            return r;
        }
        // Une classe pas encore chargée viendrait de l'ancien jar (toujours ouvert) : on la charge sans l'initialiser pour la redéfinir
        for (String name : changed.keySet()) {
            if (targets.containsKey(name)) {
                continue;
            }
            try {
                Class<?> c = Class.forName(name, false, loader);
                if (from(c, jar)) {
                    targets.put(name, c);
                } else {
                    r.skipped.add(name + " (chargée depuis un autre jar)");
                }
            } catch (ClassNotFoundException | LinkageError e) {
                r.skipped.add(name + " (non chargeable : " + e + ")");
            }
        }

        List<ClassDefinition> defs = new ArrayList<>();
        for (Class<?> c : targets.values()) {
            defs.add(new ClassDefinition(c, changed.get(c.getName())));
        }
        try {
            inst.redefineClasses(defs.toArray(new ClassDefinition[0]));
            r.redefined = defs.size();
            for (ClassDefinition d : defs) {
                running.put(d.getDefinitionClass().getName(), d.getDefinitionClassFile());
            }
        } catch (Exception | LinkageError e) {
            r.refused.add("refusé par la JVM : " + e);
        }
        return r;
    }

    private static boolean from(Class<?> c, File jar) {
        try {
            CodeSource cs = c.getProtectionDomain().getCodeSource();
            return cs != null && cs.getLocation() != null && new File(cs.getLocation().toURI()).getCanonicalFile().equals(jar);
        } catch (Exception e) {
            return false;
        }
    }

    static Map<String, byte[]> read(File jar) throws IOException {
        Map<String, byte[]> out = new HashMap<>();
        try (ZipFile zip = new ZipFile(jar)) {
            for (Enumeration<? extends ZipEntry> en = zip.entries(); en.hasMoreElements(); ) {
                ZipEntry e = en.nextElement();
                String n = e.getName();
                if (n.endsWith(".class") && !n.startsWith("META-INF/") && !n.endsWith("module-info.class") && !n.endsWith("package-info.class")) {
                    try (InputStream in = zip.getInputStream(e)) {
                        out.put(n.substring(0, n.length() - 6).replace('/', '.'), readAll(in));
                    }
                }
            }
        }
        return out;
    }

    private static byte[] readAll(InputStream in) throws IOException {
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        byte[] buf = new byte[8192];
        for (int n; (n = in.read(buf)) > 0; ) {
            out.write(buf, 0, n);
        }
        return out.toByteArray();
    }

    // ---------------------------------------------------------------- compatibilité structurelle

    /** Ce qu'HotSpot refuse de redéfinir : parent, interfaces, champs et méthodes (nom, descripteur, modificateurs), nest. */
    static List<String> diff(String name, byte[] before, byte[] after) {
        List<String> out = new ArrayList<>();
        try {
            Map<String, String> a = shape(before), b = shape(after);
            for (Map.Entry<String, String> e : a.entrySet()) {
                String k = e.getKey();
                if (!b.containsKey(k)) {
                    out.add(k + (k.startsWith("méthode") ? " supprimée" : " supprimé") + " dans " + name);
                } else if (!b.get(k).equals(e.getValue())) {
                    out.add(k + " : modifié(e) dans " + name);
                }
            }
            for (String k : b.keySet()) {
                if (!a.containsKey(k)) {
                    out.add(k + (k.startsWith("méthode") ? " ajoutée" : " ajouté") + " dans " + name);
                }
            }
        } catch (IOException | RuntimeException e) {
            out.add("classe " + name + " illisible : " + e);
        }
        return out;
    }

    /** Parseur minimal du format class : clé (membre ou propriété de classe) -> valeur à comparer. */
    private static Map<String, String> shape(byte[] bytes) throws IOException {
        DataInputStream in = new DataInputStream(new ByteArrayInputStream(bytes));
        in.skipBytes(8); // magic, versions
        int count = in.readUnsignedShort();
        String[] utf = new String[count];
        int[] ref = new int[count]; // CONSTANT_Class -> son nom
        for (int i = 1; i < count; i++) {
            int tag = in.readUnsignedByte();
            switch (tag) {
                case 1: utf[i] = in.readUTF(); break;
                case 7: case 8: case 16: case 19: case 20: ref[i] = in.readUnsignedShort(); break;
                case 15: in.skipBytes(3); break;
                case 3: case 4: case 9: case 10: case 11: case 12: case 17: case 18: in.skipBytes(4); break;
                case 5: case 6: in.skipBytes(8); i++; break;
                default: throw new IOException("constante inconnue " + tag);
            }
        }
        Map<String, String> s = new TreeMap<>();
        s.put("modificateurs de classe", Integer.toHexString(in.readUnsignedShort() & ~0x0020)); // sans ACC_SUPER
        in.skipBytes(2); // this_class
        int sup = in.readUnsignedShort();
        s.put("classe parente", sup == 0 ? "" : utf[ref[sup]]);
        List<String> itf = new ArrayList<>();
        for (int k = in.readUnsignedShort(); k > 0; k--) {
            itf.add(utf[ref[in.readUnsignedShort()]]);
        }
        s.put("interfaces", itf.toString());
        List<String> fields = new ArrayList<>();
        for (String kind : new String[]{"champ ", "méthode "}) {
            for (int k = in.readUnsignedShort(); k > 0; k--) {
                String access = Integer.toHexString(in.readUnsignedShort());
                String member = utf[in.readUnsignedShort()] + " " + utf[in.readUnsignedShort()];
                s.put(kind + member, access);
                if (kind.equals("champ ")) {
                    fields.add(member);
                }
                for (int at = in.readUnsignedShort(); at > 0; at--) {
                    in.skipBytes(2);
                    in.skipBytes(in.readInt());
                }
            }
        }
        s.put("ordre des champs", fields.toString()); // HotSpot compare les champs dans l'ordre
        // Java 11+ : HotSpot refuse aussi un changement de nest ou de sous-classes permises
        for (int at = in.readUnsignedShort(); at > 0; at--) {
            String attr = utf[in.readUnsignedShort()];
            byte[] body = new byte[in.readInt()];
            in.readFully(body);
            if (attr.equals("NestHost") || attr.equals("NestMembers") || attr.equals("PermittedSubclasses")) {
                DataInputStream b = new DataInputStream(new ByteArrayInputStream(body));
                List<String> classes = new ArrayList<>();
                for (int k = attr.equals("NestHost") ? 1 : b.readUnsignedShort(); k > 0; k--) {
                    classes.add(utf[ref[b.readUnsignedShort()]]);
                }
                s.put("attribut " + attr, classes.toString());
            }
        }
        return s;
    }
}
