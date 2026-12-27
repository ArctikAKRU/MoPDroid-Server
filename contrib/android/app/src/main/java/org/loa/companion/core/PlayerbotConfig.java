package org.loa.companion.core;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.util.LinkedHashMap;
import java.util.Map;

public final class PlayerbotConfig {
    private static final long MAX_BYTES = 1024L * 1024L;
    private static final String[] MANAGED = {
            "AiPlayerbot.Enabled",
            "AiPlayerbot.RandomBotAutologin",
            "AiPlayerbot.MinRandomBots",
            "AiPlayerbot.MaxRandomBots",
            "AiPlayerbot.RandomBotAccountCount",
            "AiPlayerbot.AddClassAccountPoolSize",
            "AiPlayerbot.DeleteRandomBotAccounts",
            "AiPlayerbot.DisabledWithoutRealPlayer",
            "AiPlayerbot.RandomBotLoginAtStartup",
            // Otherwise the password of a bot account is its name.
            "AiPlayerbot.RandomBotRandomPassword",
    };

    private PlayerbotConfig() {
    }

    public static boolean sync(Path template, Path config, int bots)
            throws IOException {
        if (bots < 0 || bots > 1000) {
            throw new IOException("INVALID_PLAYERBOTS_BOTS");
        }
        if (config == null) {
            throw new IOException("PLAYERBOTS_CONFIG_NULL");
        }
        FileModes.requireNotSymlink(config);
        boolean exists = Files.exists(config, LinkOption.NOFOLLOW_LINKS);
        if (exists) {
            if (!Files.isRegularFile(config, LinkOption.NOFOLLOW_LINKS)) {
                throw new IOException("PLAYERBOTS_CONFIG_NOT_REGULAR");
            }
            if (Files.size(config) > MAX_BYTES) {
                throw new IOException("PLAYERBOTS_CONFIG_TOO_LARGE");
            }
            String text = new String(Files.readAllBytes(config),
                    StandardCharsets.UTF_8);
            if (text.trim().isEmpty() || !text.contains("[playerbots]")) {
                throw new IOException("PLAYERBOTS_CONFIG_INVALID");
            }
            String updated = replaceManaged(text, bots);
            if (updated.equals(text)) {
                return false;
            }
            FileModes.writeAtomic(config, updated);
            return true;
        }
        if (template == null) {
            throw new IOException("PLAYERBOTS_TEMPLATE_NULL");
        }
        FileModes.requireNotSymlink(template);
        if (!Files.isRegularFile(template, LinkOption.NOFOLLOW_LINKS)) {
            throw new IOException("PLAYERBOTS_TEMPLATE_MISSING");
        }
        if (Files.size(template) > MAX_BYTES) {
            throw new IOException("PLAYERBOTS_TEMPLATE_TOO_LARGE");
        }
        String text = new String(Files.readAllBytes(template),
                StandardCharsets.UTF_8);
        String enabled = bots > 0 ? "1" : "0";
        Map<String, String> replacements = new LinkedHashMap<>();
        replacements.put("{{PLAYERBOTS_ENABLED}}", enabled);
        replacements.put("{{PLAYERBOTS_RANDOM_AUTOLOGIN}}", enabled);
        replacements.put("{{PLAYERBOTS_MIN_RANDOM_BOTS}}",
                Integer.toString(bots));
        replacements.put("{{PLAYERBOTS_MAX_RANDOM_BOTS}}",
                Integer.toString(bots));
        replacements.put("{{PLAYERBOTS_RANDOM_ACCOUNT_COUNT}}", enabled);
        replacements.put("{{PLAYERBOTS_ADDCLASS_ACCOUNT_POOL}}", "0");
        replacements.put("{{PLAYERBOTS_RANDOM_LOGIN_AT_STARTUP}}", enabled);
        for (Map.Entry<String, String> entry : replacements.entrySet()) {
            text = text.replace(entry.getKey(), entry.getValue());
        }
        if (text.contains("{{") || text.contains("}}")) {
            throw new IOException("PLAYERBOTS_TEMPLATE_UNRESOLVED");
        }
        if (!text.contains("[playerbots]")) {
            throw new IOException("PLAYERBOTS_TEMPLATE_INVALID");
        }
        FileModes.writeAtomic(config, text);
        return true;
    }

    private static String replaceManaged(String text, int bots)
            throws IOException {
        Map<String, String> values = managedValues(bots);
        Map<String, Boolean> seen = new LinkedHashMap<>();
        for (String key : MANAGED) {
            seen.put(key, Boolean.FALSE);
        }
        String[] lines = text.split("\n", -1);
        StringBuilder out = new StringBuilder(text.length() + 256);
        for (int i = 0; i < lines.length; i++) {
            String raw = lines[i];
            boolean cr = raw.endsWith("\r");
            String line = cr ? raw.substring(0, raw.length() - 1) : raw;
            String trimmed = line.trim();
            String key = "";
            if (!trimmed.isEmpty() && !trimmed.startsWith("#") &&
                    !trimmed.startsWith(";") && !trimmed.startsWith("[")) {
                int eq = line.indexOf('=');
                if (eq > 0) {
                    key = line.substring(0, eq).trim();
                }
            }
            if (values.containsKey(key)) {
                if (seen.put(key, Boolean.TRUE)) {
                    throw new IOException("PLAYERBOTS_CONFIG_DUPLICATE " + key);
                }
                out.append(key).append(" = ").append(values.get(key));
            } else {
                out.append(line);
            }
            if (cr) {
                out.append('\r');
            }
            if (i + 1 < lines.length) {
                out.append('\n');
            }
        }
        for (String key : MANAGED) {
            if (!seen.get(key)) {
                if (out.length() > 0 && out.charAt(out.length() - 1) != '\n') {
                    out.append('\n');
                }
                out.append(key).append(" = ").append(values.get(key))
                        .append('\n');
            }
        }
        return out.toString();
    }

    private static Map<String, String> managedValues(int bots) {
        String enabled = bots > 0 ? "1" : "0";
        Map<String, String> values = new LinkedHashMap<>();
        values.put("AiPlayerbot.Enabled", enabled);
        values.put("AiPlayerbot.RandomBotAutologin", enabled);
        values.put("AiPlayerbot.MinRandomBots", Integer.toString(bots));
        values.put("AiPlayerbot.MaxRandomBots", Integer.toString(bots));
        values.put("AiPlayerbot.RandomBotAccountCount", enabled);
        values.put("AiPlayerbot.AddClassAccountPoolSize", "0");
        values.put("AiPlayerbot.DeleteRandomBotAccounts", "0");
        values.put("AiPlayerbot.DisabledWithoutRealPlayer", "0");
        values.put("AiPlayerbot.RandomBotLoginAtStartup", enabled);
        values.put("AiPlayerbot.RandomBotRandomPassword", "1");
        return values;
    }
}
