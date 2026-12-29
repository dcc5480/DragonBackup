package io.github.dcc5480.dragonbackup;

import cpw.mods.fml.common.Mod;
import cpw.mods.fml.common.Mod.EventHandler;
import cpw.mods.fml.common.Loader;
import cpw.mods.fml.common.event.FMLPreInitializationEvent;
import cpw.mods.fml.common.event.FMLServerStartedEvent;
import cpw.mods.fml.common.event.FMLServerStartingEvent;
import cpw.mods.fml.common.event.FMLServerStoppedEvent;
import cpw.mods.fml.common.event.FMLServerStoppingEvent;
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
    version    = ModVersion.VALUE,
    acceptedMinecraftVersions = "[1.7.10]",
    dependencies = "required-after:Forge",
    acceptableRemoteVersions = "*"  // a server's players need not have the mod
)
public class DragonBackupMod {

    public static final String MODID  = "dragonbackup";
    public static final Logger LOGGER = LogManager.getLogger(MODID);

    public static String getModVersion() {
        return ModVersion.VALUE;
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
    public void serverStopping(FMLServerStoppingEvent event) {
        BackupProcess.onServerStopping(ForgeServerPlatform.of(net.minecraft.server.MinecraftServer.getServer()));  // before the worlds are saved
    }

    @EventHandler
    public void serverStopped(FMLServerStoppedEvent event) {
        // After stopServer(): the worlds are saved and closed, so a prepared restore can be swapped in.
        ForgeServerPlatform platform = ForgeServerPlatform.of(net.minecraft.server.MinecraftServer.getServer());
        if (platform != null) {
            platform.tasks.close();
            BackupProcess.onServerShutdownComplete(platform);
            ForgeServerPlatform.forget();
        }
    }
}
