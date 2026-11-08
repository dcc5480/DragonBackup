package io.github.dcc5480.dragonbackup;

import cpw.mods.fml.common.Mod;
import cpw.mods.fml.common.Mod.EventHandler;
import cpw.mods.fml.common.Loader;
import cpw.mods.fml.common.event.FMLPreInitializationEvent;
import cpw.mods.fml.common.event.FMLServerStartedEvent;
import cpw.mods.fml.common.event.FMLServerStartingEvent;
import cpw.mods.fml.common.event.FMLServerStoppedEvent;
import cpw.mods.fml.common.FMLCommonHandler;
import com.google.gson.JsonArray;
import com.google.gson.JsonElement;
import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import org.apache.logging.log4j.LogManager;
import org.apache.logging.log4j.Logger;
import net.minecraft.util.ChatComponentText;
import net.minecraft.util.ChatStyle;
import net.minecraft.util.EnumChatFormatting;
import net.minecraft.util.IChatComponent;
import net.minecraftforge.common.MinecraftForge;

/**
 * Forge 1.7.10 entry point for DragonBackup.
 *
 * Registers the /dragonbackup command when the server starts.
 * The backup lifecycle is the shared BackupProcess (mod-common), through ForgeServerPlatform.
 */
@Mod(
    modid      = DragonBackupMod.MODID,
    name       = "Dragon Backup",
    version    = "@MOD_VERSION@",
    acceptedMinecraftVersions = "[1.7.10]",
    dependencies = "required-after:Forge"
)
public class DragonBackupMod {

    public static final String MODID  = "dragonbackup";
    public static final Logger LOGGER = LogManager.getLogger(MODID);
    private static final String RESOURCE_EXPANDED_VERSION = readExpandedVersionFromMcmodInfo();

    public static String getModVersion() {
        if (RESOURCE_EXPANDED_VERSION != null && !RESOURCE_EXPANDED_VERSION.isEmpty()) {
            return RESOURCE_EXPANDED_VERSION;
        }
        try {
            if (Loader.instance().getIndexedModList().containsKey(MODID)) {
                String version = Loader.instance().getIndexedModList().get(MODID).getVersion();
                if (version != null && version.indexOf('@') < 0) {
                    return version;
                }
            }
        } catch (Exception e) {
            LOGGER.warn("Could not resolve Forge mod version", e);
        }
        return "unknown";
    }

    public static String getMinecraftVersion() {
        return "1.7.10";
    }

    private static String readExpandedVersionFromMcmodInfo() {
        try {
            java.io.InputStream stream = DragonBackupMod.class.getResourceAsStream("/mcmod.info");
            if (stream == null) {
                return null;
            }

            java.io.InputStreamReader reader = new java.io.InputStreamReader(stream, "UTF-8");
            try {
                JsonElement root = new JsonParser().parse(reader);
                if (root.isJsonArray()) {
                    JsonArray array = root.getAsJsonArray();
                    for (JsonElement element : array) {
                        if (!element.isJsonObject()) {
                            continue;
                        }
                        JsonObject object = element.getAsJsonObject();
                        if (!object.has("modid") || !MODID.equals(object.get("modid").getAsString())) {
                            continue;
                        }
                        if (!object.has("version") || object.get("version").isJsonNull()) {
                            return null;
                        }
                        String version = object.get("version").getAsString();
                        return version.indexOf('@') >= 0 ? null : version;
                    }
                }
            } finally {
                reader.close();
            }
        } catch (Exception e) {
            LOGGER.warn("Could not read expanded Forge mod version from mcmod.info", e);
        }
        return null;
    }

    public static IChatComponent formatChatMessage(String message) {
        ChatComponentText root = new ChatComponentText("");
        StringBuilder segment = new StringBuilder();
        ChatStyle currentStyle = new ChatStyle();

        for (int i = 0; i < message.length(); i++) {
            char ch = message.charAt(i);
            if (ch == '§' && i + 1 < message.length()) {
                char code = Character.toLowerCase(message.charAt(i + 1));
                if (isLegacyFormatCode(code)) {
                    appendFormattedSegment(root, segment, currentStyle);
                    segment.setLength(0);
                    currentStyle = applyLegacyFormat(currentStyle, code);
                    i += 1;
                    continue;
                }
            }
            segment.append(ch);
        }

        appendFormattedSegment(root, segment, currentStyle);
        return root;
    }

    private static void appendFormattedSegment(ChatComponentText root, StringBuilder segment, ChatStyle style) {
        if (segment.length() == 0) {
            return;
        }

        ChatComponentText component = new ChatComponentText(segment.toString());
        component.setChatStyle(style.createShallowCopy());
        root.appendSibling(component);
    }

    private static ChatStyle applyLegacyFormat(ChatStyle currentStyle, char code) {
        EnumChatFormatting color = legacyCodeToColor(code);
        if (color != null) {
            ChatStyle style = new ChatStyle();
            style.setColor(color);
            return style;
        }

        ChatStyle style = currentStyle.createShallowCopy();
        switch (code) {
            case 'k':
                style.setObfuscated(Boolean.TRUE);
                return style;
            case 'l':
                style.setBold(Boolean.TRUE);
                return style;
            case 'm':
                style.setStrikethrough(Boolean.TRUE);
                return style;
            case 'n':
                style.setUnderlined(Boolean.TRUE);
                return style;
            case 'o':
                style.setItalic(Boolean.TRUE);
                return style;
            case 'r':
                return new ChatStyle();
            default:
                return style;
        }
    }

    private static boolean isLegacyFormatCode(char code) {
        return legacyCodeToColor(code) != null || code == 'k' || code == 'l' || code == 'm'
            || code == 'n' || code == 'o' || code == 'r';
    }

    private static EnumChatFormatting legacyCodeToColor(char code) {
        switch (code) {
            case '0': return EnumChatFormatting.BLACK;
            case '1': return EnumChatFormatting.DARK_BLUE;
            case '2': return EnumChatFormatting.DARK_GREEN;
            case '3': return EnumChatFormatting.DARK_AQUA;
            case '4': return EnumChatFormatting.DARK_RED;
            case '5': return EnumChatFormatting.DARK_PURPLE;
            case '6': return EnumChatFormatting.GOLD;
            case '7': return EnumChatFormatting.GRAY;
            case '8': return EnumChatFormatting.DARK_GRAY;
            case '9': return EnumChatFormatting.BLUE;
            case 'a': return EnumChatFormatting.GREEN;
            case 'b': return EnumChatFormatting.AQUA;
            case 'c': return EnumChatFormatting.RED;
            case 'd': return EnumChatFormatting.LIGHT_PURPLE;
            case 'e': return EnumChatFormatting.YELLOW;
            case 'f': return EnumChatFormatting.WHITE;
            default: return null;
        }
    }

    @EventHandler
    public void preInit(FMLPreInitializationEvent event) {
        Log.setSink((level, message, error) -> {
            switch (level) {
                case ERROR:
                    LOGGER.error(message, error);
                    break;
                case WARN:
                    LOGGER.warn(message, error);
                    break;
                default:
                    LOGGER.info(message, error);
            }
        });
        DragonBackupConfig.setConfigDirectory(new java.io.File("config").toPath());
        // A restore helper still swapping in a restore (a server started again at once): wait before any world opens.
        BackupProcess.waitForRestoreHelper(StoreLocation.gameDirectory());
        DragonBackupConfig.load();
        FMLCommonHandler.instance().bus().register(new ForgeTicks());
        BackupScheduler.setTickAvailable(true);
        if (event.getSide().isClient()) {
            ForgeClientHooks hooks = new ForgeClientHooks();
            FMLCommonHandler.instance().bus().register(hooks);
            MinecraftForge.EVENT_BUS.register(hooks);
        }
    }

    @EventHandler
    public void serverStarting(FMLServerStartingEvent event) {
        event.registerServerCommand(new BackupCommand());
        LOGGER.info("DragonBackup mod initialized — use /dragonbackup start to trigger a backup.");
    }

    @EventHandler
    public void serverStarted(FMLServerStartedEvent event) {
        BackupProcess.onServerStarted(ForgeServerPlatform.of(net.minecraft.server.MinecraftServer.getServer()));
    }

    @EventHandler
    public void serverStopped(FMLServerStoppedEvent event) {
        // After stopServer(): the worlds are saved and closed, so a prepared restore can be swapped in.
        ForgeServerPlatform platform = ForgeServerPlatform.of(net.minecraft.server.MinecraftServer.getServer());
        if (platform != null) {
            platform.tasks.close();
            BackupProcess.onServerShutdownComplete(platform);
        }
    }
}
