package com.mystipixel.royaltrade.util;

import org.bukkit.configuration.InvalidConfigurationException;
import org.bukkit.configuration.file.YamlConfiguration;

import java.io.IOException;
import java.io.InputStream;
import java.io.UncheckedIOException;
import java.net.URL;
import java.net.URLConnection;
import java.nio.charset.StandardCharsets;

/** Files shipped inside the jar: read as defaults. */
public final class Bundled {

    private Bundled() {
    }

    public static YamlConfiguration yaml(String path) {
        YamlConfiguration yaml = new YamlConfiguration();
        try (InputStream in = open(path)) {
            yaml.loadFromString(new String(in.readAllBytes(), StandardCharsets.UTF_8));
        } catch (IOException e) {
            throw new UncheckedIOException("Cannot read " + path + " from the jar", e);
        } catch (InvalidConfigurationException e) {
            throw new IllegalStateException(path + " in the jar is not valid YAML", e);
        }
        return yaml;
    }

    // uncached, like JavaPlugin.getResource: a cached jar connection serves the old jar after /reload
    private static InputStream open(String path) throws IOException {
        URL url = Bundled.class.getClassLoader().getResource(path);
        if (url == null) {
            throw new IOException(path + " is missing from the jar");
        }
        URLConnection connection = url.openConnection();
        connection.setUseCaches(false);
        return connection.getInputStream();
    }
}
