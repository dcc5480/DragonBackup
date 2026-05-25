package com.example.mcbackup;

import cpw.mods.fml.common.Mod;
import cpw.mods.fml.common.Mod.EventHandler;
import cpw.mods.fml.common.Loader;
import cpw.mods.fml.common.event.FMLPreInitializationEvent;
import cpw.mods.fml.common.event.FMLServerStartedEvent;
import cpw.mods.fml.common.event.FMLServerStartingEvent;
import cpw.mods.fml.common.event.FMLServerStoppedEvent;
import cpw.mods.fml.common.FMLCommonHandler;
import org.apache.logging.log4j.LogManager;
import org.apache.logging.log4j.Logger;
import net.minecraft.util.ChatComponentText;
import net.minecraft.util.ChatStyle;
import net.minecraft.util.EnumChatFormatting;
import net.minecraft.util.IChatComponent;

/**
 * Forge 1.7.10 entry point for McBackup.
 *
 * Registers the /mcbackup command when the server starts.
 * The actual backup lifecycle lives in ForgeBackupProcess.
 */
@Mod(
    modid      = McBackupMod.MODID,
    name       = "McBackup",
    version    = "@MOD_VERSION@",
    acceptedMinecraftVersions = "[1.7.10]",
    dependencies = "required-after:Forge"
)
public class McBackupMod {

    public static final String MODID  = "mcbackup";
    public static final Logger LOGGER = LogManager.getLogger(MODID);

    public static String getModVersion() {
        try {
            if (Loader.instance().getIndexedModList().containsKey(MODID)) {
                return Loader.instance().getIndexedModList().get(MODID).getVersion();
            }
        } catch (Exception e) {
            LOGGER.warn("Could not resolve Forge mod version", e);
        }
        return "unknown";
    }

    public static String getMinecraftVersion() {
        return "1.7.10";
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
        ForgeBackupConfig.load();
        FMLCommonHandler.instance().bus().register(new ForgeBackupScheduler());
    }

    @EventHandler
    public void serverStarting(FMLServerStartingEvent event) {
        event.registerServerCommand(new BackupCommand());
        LOGGER.info("McBackup mod initialized — use /mcbackup start to trigger a backup.");
    }

    @EventHandler
    public void serverStarted(FMLServerStartedEvent event) {
        ForgeBackupProcess.onServerStarted(net.minecraft.server.MinecraftServer.getServer());
    }

    @EventHandler
    public void serverStopped(FMLServerStoppedEvent event) {
        ForgeBackupProcess.onServerStopped(net.minecraft.server.MinecraftServer.getServer());
    }
}
