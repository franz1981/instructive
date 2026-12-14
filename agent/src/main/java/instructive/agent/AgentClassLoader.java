package instructive.agent;

import java.io.IOException;
import java.net.MalformedURLException;
import java.net.URL;
import java.net.URLClassLoader;
import java.nio.file.Path;
import java.security.CodeSource;
import java.util.Enumeration;

/**
 * Loads the agent's classes from the agent jar in isolation from the application, and
 * the agent's native library on their behalf.
 *
 * <p>The agent jar is also on the system class path when the JVM starts or attaches the
 * agent, so a parent-first loader would hand every class straight back to the system
 * class loader. This one is child-first: a class or resource in the agent jar is
 * defined from the jar, and anything else (the JDK, the application) comes from the
 * parent. This class itself, and {@link InstructiveAgent}, which creates it, are always
 * the parent's, so {@code instanceof AgentClassLoader} means the same thing on both
 * sides.
 *
 * <p>A JNI library belongs to the class loader of the class that loads it, and is only
 * unloaded (calling {@code JNI_OnUnload}, which destroys the native sampler) when that
 * loader is garbage collected. Loading it through this loader, rather than the system
 * class loader, is what makes that possible. Classes defined here load it with
 * {@code System.loadLibrary}, which asks {@link #findLibrary} where it is.
 */
public final class AgentClassLoader extends URLClassLoader {
    static {
        registerAsParallelCapable();
    }

    // The temporary file the native library was extracted to, once it has been.
    private volatile Path library;

    /**
     * A loader for the agent classes in {@code agentJar}, a jar or class directory,
     * delegating everything else to {@code parent}.
     */
    public AgentClassLoader(URL agentJar, ClassLoader parent) {
        super("instructive-agent", new URL[] {agentJar}, parent);
    }

    /** A loader for the agent classes in the jar (or directory) this class came from. */
    public static AgentClassLoader forAgentJar() {
        return new AgentClassLoader(agentJar(), AgentClassLoader.class.getClassLoader());
    }

    // The jar or directory this class came from: its code source, or where its class
    // file is, for a system class loader that defines classes without a code source
    // location (IntelliJ's com.intellij.util.lang.PathClassLoader does).
    static URL agentJar() {
        CodeSource source = AgentClassLoader.class.getProtectionDomain().getCodeSource();
        if (source != null && source.getLocation() != null) {
            return source.getLocation();
        }
        String classFile = AgentClassLoader.class.getName().replace('.', '/') + ".class";
        URL resource = AgentClassLoader.class.getResource("/" + classFile);
        if (resource == null) {
            throw new IllegalStateException("can't tell where " + AgentClassLoader.class.getName() + " was loaded from");
        }
        String url = resource.toString();
        try {
            if (url.startsWith("jar:") && url.endsWith("!/" + classFile)) {
                // jar:file:/path/agent.jar!/instructive/agent/AgentClassLoader.class
                return new URL(url.substring("jar:".length(), url.length() - classFile.length() - "!/".length()));
            }
            if (url.endsWith(classFile)) {
                return new URL(url.substring(0, url.length() - classFile.length()));
            }
        } catch (MalformedURLException e) {
            throw new IllegalStateException("can't tell where the agent jar is from " + url, e);
        }
        throw new IllegalStateException("can't tell where the agent jar is from " + url);
    }

    @Override
    protected Class<?> loadClass(String name, boolean resolve) throws ClassNotFoundException {
        if (isShared(name)) {
            return super.loadClass(name, resolve);
        }
        synchronized (getClassLoadingLock(name)) {
            Class<?> loaded = findLoadedClass(name);
            if (loaded == null) {
                try {
                    loaded = findClass(name);
                } catch (ClassNotFoundException notInAgentJar) {
                    loaded = getParent().loadClass(name);
                }
            }
            if (resolve) {
                resolveClass(loaded);
            }
            return loaded;
        }
    }

    // Classes the parent always defines: the entry point, and this loader.
    private static boolean isShared(String name) {
        return name.equals(AgentClassLoader.class.getName()) || name.equals(InstructiveAgent.class.getName());
    }

    @Override
    public URL getResource(String name) {
        URL resource = findResource(name);
        return resource != null ? resource : super.getResource(name);
    }

    @Override
    public Enumeration<URL> getResources(String name) throws IOException {
        // Ours first, then the parent's: super.getResources is parent-first.
        Enumeration<URL> ours = findResources(name);
        Enumeration<URL> parents = getParent().getResources(name);
        return new Enumeration<>() {
            @Override
            public boolean hasMoreElements() {
                return ours.hasMoreElements() || parents.hasMoreElements();
            }

            @Override
            public URL nextElement() {
                return ours.hasMoreElements() ? ours.nextElement() : parents.nextElement();
            }
        };
    }

    /** Extracts the agent's native library for this platform from the jar. */
    @Override
    protected String findLibrary(String name) {
        if (!NativeLibraryLoader.LIBRARY_NAME.equals(name)) {
            return null;
        }
        String extracted = NativeLibraryLoader.extract(this);
        library = Path.of(extracted);
        return extracted;
    }

    /** Where the native library was extracted to for this loader, or null if it wasn't. */
    Path extractedLibrary() {
        return library;
    }
}
