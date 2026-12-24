package com.mystipixel.royaltrade.message;

import com.mystipixel.royalcommon.config.ConfigFile;
import com.mystipixel.royaltrade.util.Bundled;
import com.mystipixel.royaltrade.util.Text;
import net.kyori.adventure.text.Component;
import org.bukkit.command.CommandSender;
import org.bukkit.configuration.file.YamlConfiguration;

import java.util.Arrays;
import java.util.Map;
import java.util.Objects;

/**
 * Player-facing text from {@code messages.yml}. The jar's copy backs every key the server's file
 * lacks; the server's file is never rewritten.
 */
public final class MessageManager {

    // wording shipped by earlier versions; a file still holding it shows today's default instead
    private static final Map<String, String> RETIRED = Map.of(
            "coins-prompt", "&7Type an amount on the sign, or leave it blank to keep the current offer.",
            "returned-partial", "&eSome items from an interrupted trade did not fit. Make room and rejoin.",
            "returned-items", "&aYou were holding items in a trade when the server stopped. They are back in your inventory.");

    // read on every message, so a reload of the file applies at once
    private final ConfigFile file;
    // also covers a file that could not be read at startup
    private final YamlConfiguration defaults = Bundled.yaml("messages.yml");

    public MessageManager(ConfigFile file) {
        this.file = file;
    }

    public String raw(String key) {
        String value = file.yaml().getString(key);
        return value == null || value.equals(RETIRED.get(key)) ? defaults.getString(key, key) : value;
    }

    public void send(CommandSender to, String key) {
        send(to, key, Map.of());
    }

    /** {@code buttons} go behind the text, each after a space; null ones are left out. */
    public void send(CommandSender to, String key, Map<String, String> placeholders, Component... buttons) {
        String message = raw(key);
        if (message.isEmpty()) {
            return;                              // blanked out in config = deliberately silent
        }
        for (Map.Entry<String, String> entry : placeholders.entrySet()) {
            message = message.replace("{" + entry.getKey() + "}", entry.getValue());
        }
        if (Arrays.stream(buttons).allMatch(Objects::isNull)) {
            to.sendMessage(Text.color(raw("prefix") + message));      // keeps addresses in it clickable
            return;
        }
        Component line = Text.chat(raw("prefix") + message);
        for (Component button : buttons) {
            if (button != null) {
                line = line.append(Component.space()).append(button);
            }
        }
        to.sendMessage(line);
    }
}
