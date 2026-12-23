package dev.securecredentials.gradle;

import java.io.IOException;
import java.nio.file.Files;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeMap;
import java.util.regex.Pattern;
import javax.inject.Inject;
import javax.lang.model.SourceVersion;
import org.gradle.api.DefaultTask;
import org.gradle.api.GradleException;
import org.gradle.api.file.DirectoryProperty;
import org.gradle.api.file.FileSystemOperations;
import org.gradle.api.provider.Property;
import org.gradle.api.provider.SetProperty;
import org.gradle.api.tasks.CacheableTask;
import org.gradle.api.tasks.Input;
import org.gradle.api.tasks.Optional;
import org.gradle.api.tasks.OutputDirectory;
import org.gradle.api.tasks.TaskAction;

/** Generates source code with property names and a reader for the packaged properties file. */
@CacheableTask
public abstract class GenerateCredentialsAccessor extends DefaultTask {
    private static final Pattern METHOD_KEY = Pattern.compile("[A-Za-z][A-Za-z0-9]*(?:[._-][A-Za-z0-9]+)*");
    private static final Set<String> RESERVED_METHODS = Set.of(
            "clone", "finalize", "getClass", "hashCode", "loadProperties", "notify", "notifyAll", "toString", "wait");
    private static final Set<String> RESTRICTED_CLASS_NAMES = Set.of("permits", "record", "sealed", "var", "yield");
    private static final String SOURCE = """
            package @package@;

            public final class @class@ {
                private @class@() {}

                /**
                 * Returns a property from the credentials file packaged with the application.
                 * @throws java.lang.IllegalStateException if the file or property is missing
                 */
                public static java.lang.String get(@contextPrefix@java.lang.String key) {
                    java.lang.String value = loadProperties(@contextArgument@).getProperty(key);
                    if (value == null) {
                        throw new java.lang.IllegalStateException("Missing secure credentials property: " + key);
                    }
                    return value;
                }
            """;

    private static final String CLASSPATH_READER = """

                private static java.util.Properties properties;

                private static synchronized java.util.Properties loadProperties() {
                    if (properties == null) {
                        try (java.io.InputStream input =
                                @class@.class.getResourceAsStream("/secure-credentials.properties")) {
                            if (input == null) {
                                throw new java.lang.IllegalStateException("Missing secure-credentials.properties.");
                            }
                            java.util.Properties loaded = new java.util.Properties();
                            loaded.load(input);
                            properties = loaded;
                        } catch (java.io.IOException | java.lang.IllegalArgumentException error) {
                            throw new java.lang.IllegalStateException("Could not read secure-credentials.properties.");
                        }
                    }
                    return properties;
                }
            """;

    private static final String ANDROID_ASSET_READER = """

                private static java.util.Properties loadProperties(android.content.Context context) {
                    try (java.io.InputStream input = context.getAssets().open("secure-credentials.properties")) {
                        java.util.Properties loaded = new java.util.Properties();
                        loaded.load(input);
                        return loaded;
                    } catch (java.io.FileNotFoundException error) {
                        throw new java.lang.IllegalStateException("Missing Android asset secure-credentials.properties.");
                    } catch (java.io.IOException | java.lang.IllegalArgumentException error) {
                        throw new java.lang.IllegalStateException("Could not read Android asset secure-credentials.properties.");
                    }
                }
            """;

    @Input
    public abstract Property<String> getClassName();

    @Input
    public abstract SetProperty<String> getKeys();

    @Optional
    @Input
    public abstract Property<Boolean> getAndroidAssets();

    @OutputDirectory
    public abstract DirectoryProperty getOutputDirectory();

    @Inject
    protected abstract FileSystemOperations getFileSystemOperations();

    static void validateClassName(String name) {
        int separator = name == null ? -1 : name.lastIndexOf('.');
        if (separator < 1 || !SourceVersion.isName(name)
                || RESTRICTED_CLASS_NAMES.contains(name.substring(separator + 1))) {
            throw new GradleException("Use a fully qualified Java class name for the credentials accessor.");
        }
    }

    @TaskAction
    public void generate() throws IOException {
        String name = getClassName().get();
        int separator = name.lastIndexOf('.');
        String packageName = name.substring(0, separator);
        String className = name.substring(separator + 1);
        boolean androidAssets = getAndroidAssets().getOrElse(false);
        String contextParameter = androidAssets ? "android.content.Context context" : "";
        String contextArgument = androidAssets ? "context" : "";
        StringBuilder source = new StringBuilder(SOURCE
                .replace("@package@", packageName)
                .replace("@class@", className)
                .replace("@contextPrefix@", androidAssets ? contextParameter + ", " : "")
                .replace("@contextArgument@", contextArgument));
        source.append(androidAssets ? ANDROID_ASSET_READER : CLASSPATH_READER.replace("@class@", className));
        methods(getKeys().get()).forEach((method, keys) -> {
            if (keys.size() == 1) {
                source.append("""

                            public static java.lang.String @method@(@contextParameter@) {
                                return get(@contextPrefix@"@key@");
                            }
                        """.replace("@method@", method).replace("@key@", keys.get(0))
                        .replace("@contextParameter@", contextParameter)
                        .replace("@contextPrefix@", androidAssets ? contextArgument + ", " : ""));
            }
        });
        source.append("}\n");

        var directory = getOutputDirectory().get().getAsFile();
        getFileSystemOperations().delete(spec -> spec.delete(directory));
        var packageDirectory = directory.toPath().resolve(packageName.replace('.', '/'));
        Files.createDirectories(packageDirectory);
        Files.writeString(packageDirectory.resolve(className + ".java"), source);
    }

    private static Map<String, List<String>> methods(Set<String> keys) {
        Map<String, List<String>> methods = new TreeMap<>();
        for (String key : keys) {
            if (!METHOD_KEY.matcher(key).matches()) {
                continue;
            }
            String[] parts = key.split("[._-]");
            StringBuilder method = new StringBuilder(parts[0]);
            method.setCharAt(0, Character.toLowerCase(method.charAt(0)));
            for (int index = 1; index < parts.length; index++) {
                String part = parts[index];
                method.append(Character.toUpperCase(part.charAt(0))).append(part.substring(1));
            }
            String name = method.toString();
            if (!SourceVersion.isKeyword(name) && !RESERVED_METHODS.contains(name)) {
                methods.computeIfAbsent(name, ignored -> new ArrayList<>()).add(key);
            }
        }
        return methods;
    }
}
