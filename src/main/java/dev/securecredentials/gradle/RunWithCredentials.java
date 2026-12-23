package dev.securecredentials.gradle;

import java.io.ByteArrayInputStream;
import java.io.IOException;
import java.io.OutputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.attribute.AclEntry;
import java.nio.file.attribute.AclEntryPermission;
import java.nio.file.attribute.AclEntryType;
import java.nio.file.attribute.AclFileAttributeView;
import java.util.Arrays;
import java.util.EnumSet;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.regex.Pattern;
import javax.inject.Inject;
import org.gradle.api.DefaultTask;
import org.gradle.api.GradleException;
import org.gradle.api.file.DirectoryProperty;
import org.gradle.api.file.FileSystemOperations;
import org.gradle.api.provider.ListProperty;
import org.gradle.api.provider.MapProperty;
import org.gradle.api.provider.Property;
import org.gradle.api.services.ServiceReference;
import org.gradle.api.tasks.Input;
import org.gradle.api.tasks.Internal;
import org.gradle.api.tasks.Optional;
import org.gradle.api.tasks.TaskAction;
import org.gradle.api.tasks.UntrackedTask;
import org.gradle.process.ExecOperations;

@UntrackedTask(because = "Fetches live credentials and invokes an external command.")
public abstract class RunWithCredentials extends DefaultTask {
    private static final String API_TOKEN = "SCS_TOKEN";
    private static final Pattern ENV_NAME = Pattern.compile("[A-Za-z_][A-Za-z0-9_]*");

    public RunWithCredentials() {
        setGroup(SecureCredentialsPlugin.TASK_GROUP);
    }

    @ServiceReference("secureCredentials")
    public abstract Property<SecureCredentials> getCredentials();

    @Input
    public abstract Property<String> getExecutable();

    /** Command arguments containing only non-confidential configuration. */
    @Input
    public abstract ListProperty<String> getArguments();

    @Internal
    public abstract DirectoryProperty getWorkingDirectory();

    /** Maps environment variable names to API value names. */
    @Input
    public abstract MapProperty<String, String> getEnvironmentSecrets();

    /** Maps environment variable names to temporary file paths populated from API values. */
    @Input
    public abstract MapProperty<String, String> getFileSecrets();

    @Input
    @Optional
    public abstract Property<String> getStdinSecret();

    @Inject
    protected abstract ExecOperations getExecOperations();

    @Inject
    protected abstract FileSystemOperations getFileSystemOperations();

    @TaskAction
    public void runCommand() throws IOException {
        Map<String, String> environmentSecrets = getEnvironmentSecrets().get();
        Map<String, String> fileSecrets = getFileSecrets().get();
        Set<String> replacedVariables = new HashSet<>(Set.of(API_TOKEN));
        validateDestinations(environmentSecrets, replacedVariables);
        validateDestinations(fileSecrets, replacedVariables);

        try (TemporaryFiles temporary = new TemporaryFiles()) {
            Map<String, String> childValues = new HashMap<>();
            for (Map.Entry<String, String> entry : environmentSecrets.entrySet()) {
                byte[] bytes = getCredentials().get().read(entry.getValue());
                try {
                    String value = new String(bytes, StandardCharsets.UTF_8);
                    if (value.indexOf(0) >= 0) {
                        throw new GradleException("An environment value contains a NUL character. Use a file or stdin.");
                    }
                    childValues.put(entry.getKey(), value);
                } finally {
                    Arrays.fill(bytes, (byte) 0);
                }
            }
            for (Map.Entry<String, String> entry : fileSecrets.entrySet()) {
                byte[] bytes = getCredentials().get().read(entry.getValue());
                try {
                    childValues.put(entry.getKey(), temporary.write(bytes).toString());
                } finally {
                    Arrays.fill(bytes, (byte) 0);
                }
            }
            byte[] stdin = getStdinSecret().isPresent()
                    ? getCredentials().get().read(getStdinSecret().get()) : new byte[0];
            try {
                int status = execute(childValues, replacedVariables, stdin);
                if (status != 0) {
                    throw new GradleException("The confidential command exited with status " + status + ".");
                }
                getLogger().lifecycle("The confidential command completed.");
            } finally {
                Arrays.fill(stdin, (byte) 0);
            }
        }
    }

    private int execute(Map<String, String> childValues, Set<String> replacedVariables, byte[] stdin) {
        return getExecOperations().exec(spec -> {
            spec.executable(getExecutable().get());
            spec.args(getArguments().get());
            if (getWorkingDirectory().isPresent()) {
                spec.workingDir(getWorkingDirectory().get().getAsFile());
            }
            Map<String, Object> environment = new HashMap<>(spec.getEnvironment());
            environment.keySet().removeIf(name -> replacedVariables.contains(name.toUpperCase(Locale.ROOT)));
            environment.putAll(childValues);
            spec.setEnvironment(environment);
            spec.setStandardInput(new ByteArrayInputStream(stdin));
            spec.setStandardOutput(OutputStream.nullOutputStream());
            spec.setErrorOutput(OutputStream.nullOutputStream());
            spec.setIgnoreExitValue(true);
        }).getExitValue();
    }

    private static void validateDestinations(Map<String, String> entries, Set<String> destinations) {
        for (String name : entries.keySet()) {
            if (!ENV_NAME.matcher(name).matches() || !destinations.add(name.toUpperCase(Locale.ROOT))) {
                throw new GradleException("Invalid, duplicate, or reserved destination environment variable.");
            }
        }
    }

    private static void restrictAcl(Path path) throws IOException {
        AclFileAttributeView acl = Files.getFileAttributeView(path, AclFileAttributeView.class);
        if (acl != null) {
            acl.setAcl(List.of(AclEntry.newBuilder()
                    .setType(AclEntryType.ALLOW)
                    .setPrincipal(acl.getOwner())
                    .setPermissions(EnumSet.allOf(AclEntryPermission.class))
                    .build()));
        }
    }

    private final class TemporaryFiles implements AutoCloseable {
        private Path directory;

        Path write(byte[] bytes) throws IOException {
            if (directory == null) {
                directory = Files.createTempDirectory("scs-process-");
                restrictAcl(directory);
            }
            Path file = Files.createTempFile(directory, "value-", ".tmp");
            restrictAcl(file);
            return Files.write(file, bytes);
        }

        @Override
        public void close() {
            if (directory != null) {
                getFileSystemOperations().delete(spec -> spec.delete(directory));
            }
        }
    }
}
