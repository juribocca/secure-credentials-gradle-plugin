package dev.securecredentials.gradle;

import groovy.json.JsonException;
import groovy.json.JsonSlurper;
import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.time.format.DateTimeParseException;
import java.util.Arrays;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.regex.Pattern;
import java.util.stream.Collectors;
import org.gradle.api.DefaultTask;
import org.gradle.api.GradleException;
import org.gradle.api.provider.Property;
import org.gradle.api.services.ServiceReference;
import org.gradle.api.tasks.TaskAction;
import org.gradle.api.tasks.UntrackedTask;

@UntrackedTask(because = "Fetches current key metadata from the API.")
public abstract class ShowKeyIdentity extends DefaultTask {
    private static final Pattern INTEGRATOR = Pattern.compile("[\\p{L}\\p{M}\\p{N}\\p{P}\\p{S}\\p{Zs}]{1,64}");

    @ServiceReference("secureCredentials")
    public abstract Property<SecureCredentials> getCredentials();

    @TaskAction
    public void showIdentity() {
        byte[] payload = getCredentials().get().keyIdentity();
        try {
            KeyIdentity identity = KeyIdentity.parse(payload);
            getLogger().lifecycle("Key ID: {}", identity.id());
            getLogger().lifecycle("Integrator: {}", identity.integrator());
            getLogger().lifecycle("Role: {}", identity.role());
            getLogger().lifecycle("Expires at: {}", identity.expiresAt());
            getLogger().lifecycle("Allowed secret names: {}", identity.allowedNames());
        } finally {
            Arrays.fill(payload, (byte) 0);
        }
    }

    private record KeyIdentity(String id, String integrator, String role, Instant expiresAt, String allowedNames) {
        static KeyIdentity parse(byte[] payload) {
            try {
                Object json = new JsonSlurper().parseText(new String(payload, StandardCharsets.UTF_8));
                if (json instanceof Map<?, ?> fields
                        && fields.containsKey("id")
                        && fields.get("integrator") instanceof String integrator
                        && INTEGRATOR.matcher(integrator).matches()
                        && fields.get("role") instanceof String role
                        && ("READER".equals(role) || "ADMIN".equals(role))
                        && fields.get("expiresAt") instanceof String expiry
                        && fields.get("allowedNames") instanceof List<?> names
                        && names.size() <= 100 && names.stream().allMatch(KeyIdentity::isName)) {
                    String id = keyId(fields.get("id"));
                    String allowed = names.stream().map(String.class::cast).sorted().collect(Collectors.joining(", "));
                    return new KeyIdentity(id, integrator, role, Instant.parse(expiry),
                            allowed.isEmpty() ? "(none)" : allowed);
                }
            } catch (JsonException | DateTimeParseException | IllegalArgumentException ignored) {
                // Avoid including any part of the server response in the error.
            }
            throw new GradleException("The secrets API returned invalid key metadata.");
        }

        private static boolean isName(Object value) {
            return value instanceof String name && SecureCredentials.SECRET_NAME.matcher(name).matches();
        }

        private static String keyId(Object value) {
            if (value == null) {
                return "(unavailable)";
            }
            if (value instanceof String id && UUID.fromString(id).toString().equals(id)) {
                return id;
            }
            throw new IllegalArgumentException("Invalid key ID.");
        }
    }
}
