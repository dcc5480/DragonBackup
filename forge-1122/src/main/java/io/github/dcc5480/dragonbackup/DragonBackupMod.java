package io.github.dcc5480.dragonbackup;

import net.minecraft.server.MinecraftServer;
import net.minecraftforge.common.MinecraftForge;
import net.minecraftforge.fml.common.FMLCommonHandler;
import net.minecraftforge.fml.common.Loader;
import net.minecraftforge.fml.common.Mod;
import net.minecraftforge.fml.common.Mod.EventHandler;
import net.minecraftforge.fml.common.event.FMLPreInitializationEvent;
import net.minecraftforge.fml.common.event.FMLServerStartedEvent;
import net.minecraftforge.fml.common.event.FMLServerStartingEvent;
import net.minecraftforge.fml.common.event.FMLServerStoppedEvent;
import net.minecraftforge.fml.common.event.FMLServerStoppingEvent;
import com.google.gson.JsonArray;
import com.google.gson.JsonElement;
import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import org.apache.logging.log4j.LogManager;
import org.apache.logging.log4j.Logger;
import net.minecraft.util.text.ITextComponent;
import net.minecraft.util.text.Style;
import net.minecraft.util.text.TextComponentString;
import net.minecraft.util.text.TextFormatting;

/**
 * Forge 1.12.2 entry point for DragonBackup.
 *
 * Registers the /dragonbackup command when the server starts.
 * The backup lifecycle is the shared BackupProcess (mod-common), through ForgeServerPlatform.
 */
@Mod(
    modid      = DragonBackupMod.MODID,
    name       = "Dragon Backup",
    version    = ModVersion.VALUE,
    acceptedMinecraftVersions = VersionCalls.MINECRAFT_VERSIONS,
    dependencies = VersionCalls.DEPENDENCIES,
    acceptableRemoteVersions = "*"
)
public class DragonBackupMod {

    public static final String MODID  = "dragonbackup";
    public static final Logger LOGGER = LogManager.getLogger(MODID);

    public static String getModVersion() {
        return ModVersion.VALUE;
    }

    public static String getMinecraftVersion() {
        return Loader.MC_VERSION;
    }

    public static ITextComponent formatChatMessage(String message) {
        TextComponentString root = new TextComponentString("");
        StringBuilder segment = new StringBuilder();
        Style currentStyle = new Style();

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

    private static void appendFormattedSegment(TextComponentString root, StringBuilder segment, Style style) {
        if (segment.length() == 0) {
            return;
        }

        TextComponentString component = new TextComponentString(segment.toString());
        component.setStyle(style.createShallowCopy());
        root.appendSibling(component);
    }

    private static Style applyLegacyFormat(Style currentStyle, char code) {
        TextFormatting color = legacyCodeToColor(code);
        if (color != null) {
            Style style = new Style();
            style.setColor(color);
            return style;
        }

        Style style = currentStyle.createShallowCopy();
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
                return new Style();
            default:
                return style;
        }
    }

    private static boolean isLegacyFormatCode(char code) {
        return legacyCodeToColor(code) != null || code == 'k' || code == 'l' || code == 'm'
            || code == 'n' || code == 'o' || code == 'r';
    }

    private static TextFormatting legacyCodeToColor(char code) {
        switch (code) {
            case '0': return TextFormatting.BLACK;
            case '1': return TextFormatting.DARK_BLUE;
            case '2': return TextFormatting.DARK_GREEN;
            case '3': return TextFormatting.DARK_AQUA;
            case '4': return TextFormatting.DARK_RED;
            case '5': return TextFormatting.DARK_PURPLE;
            case '6': return TextFormatting.GOLD;
            case '7': return TextFormatting.GRAY;
            case '8': return TextFormatting.DARK_GRAY;
            case '9': return TextFormatting.BLUE;
            case 'a': return TextFormatting.GREEN;
            case 'b': return TextFormatting.AQUA;
            case 'c': return TextFormatting.RED;
            case 'd': return TextFormatting.LIGHT_PURPLE;
            case 'e': return TextFormatting.YELLOW;
            case 'f': return TextFormatting.WHITE;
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
        MinecraftForge.EVENT_BUS.register(new ForgeTicks());
        BackupScheduler.setTickAvailable(true);
        if (event.getSide().isClient()) {
            MinecraftForge.EVENT_BUS.register(new ForgeClientHooks());
        }
    }

    @EventHandler
    public void serverStarting(FMLServerStartingEvent event) {
        event.registerServerCommand(new BackupCommand());
        LOGGER.info("DragonBackup mod initialized — use /dragonbackup start to trigger a backup.");
    }

    /** The running server, kept for serverStopped: Forge 1.10.2 and older no longer report it there. */
    private MinecraftServer server;

    @EventHandler
    public void serverStarted(FMLServerStartedEvent event) {
        server = FMLCommonHandler.instance().getMinecraftServerInstance();
        BackupProcess.onServerStarted(ForgeServerPlatform.of(server));
    }

    @EventHandler
    public void serverStopping(FMLServerStoppingEvent event) {
        BackupProcess.onServerStopping(ForgeServerPlatform.of(server));  // before the worlds are saved
    }

    @EventHandler
    public void serverStopped(FMLServerStoppedEvent event) {
        // After stopServer(): the worlds are saved and closed, so a prepared restore can be swapped in.
        MinecraftServer stopped = FMLCommonHandler.instance().getMinecraftServerInstance();
        ForgeServerPlatform platform = ForgeServerPlatform.of(stopped != null ? stopped : server);
        server = null;
        if (platform != null) {
            platform.tasks.close();
            BackupProcess.onServerShutdownComplete(platform);
            ForgeServerPlatform.forget();
        }
    }
}
