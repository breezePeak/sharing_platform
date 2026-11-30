package com.siwei.config;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.io.IOException;
import java.nio.file.Path;
import java.util.Arrays;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.concurrent.FutureTask;
import java.util.concurrent.TimeUnit;
import org.springframework.boot.SpringApplication;
import org.springframework.boot.env.YamlPropertySourceLoader;
import org.springframework.core.env.Profiles;
import org.springframework.core.env.ConfigurableEnvironment;
import org.springframework.core.env.Environment;
import org.springframework.core.io.ByteArrayResource;
import org.springframework.core.io.ClassPathResource;

/** Loads the optional Windows-user-protected configuration included in a local JAR. */
public final class EmbeddedLocalConfig {
    private static final String BUNDLE_SOURCE = "embeddedLocalPlatform";
    private static final int MAX_CONFIG_BYTES = 64 * 1024;
    private static final String DECRYPT = "$ErrorActionPreference='Stop'; Add-Type -AssemblyName System.Security; "
            + "$inputBytes=New-Object System.IO.MemoryStream; [Console]::OpenStandardInput().CopyTo($inputBytes); "
            + "$decoded=[System.Security.Cryptography.ProtectedData]::Unprotect($inputBytes.ToArray(),$null,'CurrentUser'); "
            + "try { [Console]::OpenStandardOutput().Write($decoded,0,$decoded.Length) } "
            + "finally { [Array]::Clear($decoded,0,$decoded.Length) }";

    private EmbeddedLocalConfig() { }

    public static void configure(SpringApplication application) {
        var bundle = new ClassPathResource("local-platform.dpapi");
        if (!bundle.exists()) return;
        application.setDefaultProperties(Map.of("spring.profiles.default", "local"));
        application.addInitializers(context -> {
            var environment = context.getEnvironment();
            if (!environment.acceptsProfiles(Profiles.of("local & !test & !prod"))) return;
            byte[] config = unpack(bundle);
            try {
                for (var source : new YamlPropertySourceLoader().load(BUNDLE_SOURCE, new ByteArrayResource(config))) {
                    environment.getPropertySources().addLast(source);
                }
            } catch (IOException | RuntimeException error) {
                throw new IllegalStateException("内置本机配置无法读取，请重新打包本机 JAR。");
            } finally {
                Arrays.fill(config, (byte) 0);
            }
        });
    }

    static Iterable<JsonNode> passwordUpgrades(Environment environment) {
        if (!(environment instanceof ConfigurableEnvironment)) return List.of();
        for (var source : ((ConfigurableEnvironment) environment).getPropertySources()) {
            if (!source.getName().startsWith(BUNDLE_SOURCE) || !source.containsProperty("local-platform.password-upgrades")) continue;
            if (!Objects.equals(source.getProperty("DB_URL"), environment.getProperty("spring.datasource.url"))
                    || !Objects.equals(source.getProperty("DB_USERNAME"), environment.getProperty("spring.datasource.username"))
                    || !Objects.equals(source.getProperty("DB_PASSWORD"), environment.getProperty("spring.datasource.password"))) return List.of();
            try {
                JsonNode upgrades = new ObjectMapper().readTree((String) source.getProperty("local-platform.password-upgrades"));
                if (upgrades.isArray()) return upgrades;
            } catch (IOException error) { /* Invalid bundles fail without printing credential data. */ }
            throw new IllegalStateException("本机连接密码迁移配置无效。");
        }
        return List.of();
    }

    private static byte[] unpack(ClassPathResource bundle) {
        Process process = null;
        try (var resource = bundle.getInputStream()) {
            byte[] encrypted = resource.readNBytes(MAX_CONFIG_BYTES + 1);
            if (encrypted.length == 0 || encrypted.length > MAX_CONFIG_BYTES) throw new IOException();
            String windows = System.getenv("SystemRoot");
            if (windows == null) throw new IOException();
            String powershell = Path.of(windows, "System32", "WindowsPowerShell", "v1.0", "powershell.exe").toString();
            process = new ProcessBuilder(powershell, "-NoProfile", "-NonInteractive", "-Command", DECRYPT)
                    .redirectError(ProcessBuilder.Redirect.DISCARD).start();
            Process child = process;
            var read = new FutureTask<byte[]>(() -> {
                try (var input = child.getOutputStream()) { input.write(encrypted); }
                try (var output = child.getInputStream()) { return output.readNBytes(MAX_CONFIG_BYTES + 1); }
            });
            var exchange = new Thread(read, "embedded-local-config");
            exchange.setDaemon(true);
            exchange.start();
            byte[] result = read.get(15, TimeUnit.SECONDS);
            if (child.waitFor(1, TimeUnit.SECONDS) && child.exitValue() == 0
                    && result.length > 0 && result.length <= MAX_CONFIG_BYTES) return result;
            Arrays.fill(result, (byte) 0);
        } catch (InterruptedException error) {
            Thread.currentThread().interrupt();
        } catch (IOException | java.util.concurrent.ExecutionException | java.util.concurrent.TimeoutException error) {
            // Avoid surfacing native command output or configuration data during startup failures.
        } finally {
            if (process != null && process.isAlive()) process.destroyForcibly();
        }
        throw new IllegalStateException("无法解开内置本机配置。请用打包时的 Windows 用户在原机器上启动此 JAR。");
    }
}
