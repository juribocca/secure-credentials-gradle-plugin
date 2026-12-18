package dev.securecredentials.gradle;

import java.io.IOException;
import java.io.InputStream;
import java.net.URI;
import java.net.SocketTimeoutException;
import java.nio.file.Files;
import java.nio.file.NoSuchFileException;
import java.nio.file.InvalidPathException;
import java.nio.file.Path;
import java.security.GeneralSecurityException;
import java.security.KeyStore;
import java.security.cert.CertificateFactory;
import java.util.Arrays;
import java.util.Properties;
import java.util.regex.Pattern;
import javax.net.ssl.HttpsURLConnection;
import javax.net.ssl.SSLContext;
import javax.net.ssl.SSLException;
import javax.net.ssl.TrustManagerFactory;
import org.gradle.api.GradleException;
import org.gradle.api.file.RegularFileProperty;
import org.gradle.api.provider.Property;
import org.gradle.api.services.BuildService;
import org.gradle.api.services.BuildServiceParameters;

public abstract class SecureCredentials implements BuildService<SecureCredentials.Parameters> {
    private static final URI DEFAULT_API_ORIGIN = URI.create("https://secrets.example.invalid");
    private static final String TOKEN_PROPERTY = "secureCredentials.token";
    static final Pattern SECRET_NAME = Pattern.compile("[a-z][a-z0-9_]{0,63}");
    private static final Pattern TOKEN = Pattern.compile("[A-Za-z0-9_-]{32,256}");
    private static final int MAX_SECRET_BYTES = 64 * 1024;
    private static final String OCTET_STREAM = "application/octet-stream";
    private static final String JSON = "application/json";
    private static final int TIMEOUT_MILLIS = 5_000;

    public interface Parameters extends BuildServiceParameters {
        RegularFileProperty getUserPropertiesFile();

        Property<Boolean> getBuildCacheRequested();
    }

    /**
     * Fetches a named value for immediate use inside a task action.
     * The caller owns the returned bytes and should clear them when finished.
     */
    public byte[] read(String name) {
        if (name == null || !SECRET_NAME.matcher(name).matches()) {
            throw new GradleException("Invalid secret name.");
        }

        return fetch("/v1/secrets/" + name, OCTET_STREAM, "Could not read a secret over HTTPS.");
    }

    byte[] keyIdentity() {
        return fetch("/v1/me", JSON, "Could not read API key metadata over HTTPS.");
    }

    private byte[] fetch(String path, String mediaType, String ioError) {
        URI endpoint = endpoint().resolve(path);
        String token = token();

        try {
            HttpsURLConnection connection = (HttpsURLConnection) endpoint.toURL().openConnection();
            try {
                return readResponse(connection, token, mediaType);
            } finally {
                connection.disconnect();
            }
        } catch (SocketTimeoutException exception) {
            throw new GradleException("The connection to the secrets API timed out.");
        } catch (SSLException | GeneralSecurityException | InvalidPathException exception) {
            throw new GradleException("Could not establish HTTPS trust for the secrets API.");
        } catch (IOException exception) {
            throw new GradleException(ioError);
        }
    }

    void requireBuildCacheDisabledForEmbedding() {
        if (getParameters().getBuildCacheRequested().get()) {
            throw new GradleException("Embedding credentials requires --no-build-cache. Downstream outputs can contain them.");
        }
    }

    private String token() {
        String token = System.getenv("SCS_TOKEN");
        if (token == null) {
            token = localToken();
        }
        if (token == null || !TOKEN.matcher(token).matches()) {
            throw new GradleException("Set a valid SCS_TOKEN or " + TOKEN_PROPERTY + " in the Gradle User Home.");
        }
        return token;
    }

    private String localToken() {
        Path file = getParameters().getUserPropertiesFile().get().getAsFile().toPath();
        Properties properties = new Properties();
        try (InputStream stream = Files.newInputStream(file)) {
            properties.load(stream);
            return properties.getProperty(TOKEN_PROPERTY);
        } catch (NoSuchFileException exception) {
            return null;
        } catch (IOException | IllegalArgumentException exception) {
            throw new GradleException("Could not read gradle.properties in the Gradle User Home.");
        }
    }

    private static URI endpoint() {
        String configuredOrigin = System.getenv("SCS_API_URL");
        if (configuredOrigin == null && DEFAULT_API_ORIGIN.getHost().endsWith(".invalid")) {
            throw new GradleException("The default API URL is a placeholder. Set SCS_API_URL.");
        }

        URI origin = DEFAULT_API_ORIGIN;
        try {
            if (configuredOrigin != null) {
                origin = URI.create(configuredOrigin);
            }
        } catch (IllegalArgumentException exception) {
            throw new GradleException("SCS_API_URL must be an HTTPS origin.");
        }
        String path = origin.getRawPath();
        if (!"https".equals(origin.getScheme()) || origin.getHost() == null
                || origin.getRawUserInfo() != null || origin.getRawQuery() != null
                || origin.getRawFragment() != null || (!path.isEmpty() && !"/".equals(path))
                || origin.getPort() == 0 || origin.getPort() > 65535) {
            throw new GradleException("SCS_API_URL must be an HTTPS origin.");
        }
        return origin;
    }

    private static byte[] readResponse(HttpsURLConnection connection, String token, String mediaType)
            throws IOException, GeneralSecurityException {
        connection.setRequestProperty("Authorization", "Bearer " + token);
        connection.setRequestProperty("Accept", mediaType);
        connection.setConnectTimeout(TIMEOUT_MILLIS);
        connection.setReadTimeout(TIMEOUT_MILLIS);
        connection.setInstanceFollowRedirects(false);
        connection.setUseCaches(false);

        String certificatePath = System.getenv("SCS_CA_CERT");
        if (certificatePath != null && !certificatePath.isBlank()) {
            connection.setSSLSocketFactory(trustCertificate(certificatePath).getSocketFactory());
        }

        int status = connection.getResponseCode();
        if (status != 200) {
            throw new GradleException("The secrets API returned HTTP " + status + ". " + statusDescription(status));
        }
        String contentType = connection.getContentType();
        if (JSON.equals(mediaType) && contentType != null) {
            contentType = contentType.split(";", 2)[0].strip();
        }
        if (!mediaType.equalsIgnoreCase(contentType)) {
            throw new GradleException("The secrets API returned an unexpected content type.");
        }
        String encoding = connection.getContentEncoding();
        if (encoding != null && !"identity".equalsIgnoreCase(encoding)) {
            throw new GradleException("The secrets API returned an unsupported content encoding.");
        }

        long length = connection.getContentLengthLong();
        if (length == 0 || length > MAX_SECRET_BYTES) {
            throw new GradleException("The secrets API returned an invalid payload size.");
        }
        try (InputStream stream = connection.getInputStream()) {
            byte[] value = stream.readNBytes(MAX_SECRET_BYTES + 1);
            if (value.length == 0 || value.length > MAX_SECRET_BYTES || (length >= 0 && value.length != length)) {
                Arrays.fill(value, (byte) 0);
                throw new GradleException("The secrets API returned an invalid payload size.");
            }
            return value;
        }
    }

    private static String statusDescription(int status) {
        return switch (status) {
            case 401 -> "The API token is missing, invalid, or expired.";
            case 403 -> "The API denied access to the requested value.";
            case 404 -> "The requested value is unavailable.";
            case 429 -> "The API rate limit was reached.";
            default -> status >= 500 && status <= 599 ? "The API is currently unavailable." : "The API request failed.";
        };
    }

    private static SSLContext trustCertificate(String path) throws IOException, GeneralSecurityException {
        KeyStore trustStore = KeyStore.getInstance("PKCS12");
        trustStore.load(null);
        try (InputStream stream = Files.newInputStream(Path.of(path))) {
            trustStore.setCertificateEntry("secrets-api",
                    CertificateFactory.getInstance("X.509").generateCertificate(stream));
        }

        TrustManagerFactory trustManagers = TrustManagerFactory.getInstance(TrustManagerFactory.getDefaultAlgorithm());
        trustManagers.init(trustStore);
        SSLContext context = SSLContext.getInstance("TLS");
        context.init(null, trustManagers.getTrustManagers(), null);
        return context;
    }
}
