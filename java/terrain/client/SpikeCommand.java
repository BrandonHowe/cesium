package terrain.client;

import java.util.List;
import net.minecraft.command.CommandBase;
import net.minecraft.command.CommandException;
import net.minecraft.command.ICommandSender;
import net.minecraft.util.BlockPos;
import net.minecraft.util.ChatComponentText;

/**
 * Client-side {@code /cesiumspikes} command for toggling the zero-overhead
 * 1-second worst-frame spike profiler at runtime.
 */
public final class SpikeCommand extends CommandBase {
    @Override public String func_71517_b() {
        return "cesiumspikes";
    }

    @Override public String func_71518_a(ICommandSender sender) {
        return "/cesiumspikes [toggle|on [seconds]|off|status]";
    }

    @Override public int func_82362_a() {
        return 0;
    }

    @Override public boolean func_71519_b(ICommandSender sender) {
        return true;
    }

    @Override public void func_71515_b(ICommandSender sender, String[] args) throws CommandException {
        String[] response = execute(args);
        for (int i = 0; i < response.length; i++) {
            sender.func_145747_a(new ChatComponentText(response[i]));
        }
    }

    @Override public List<String> func_180525_a(ICommandSender sender, String[] args, BlockPos pos) {
        if (args.length == 1) return func_71530_a(args, "toggle", "on", "off", "status");
        if (args.length == 2 && "on".equalsIgnoreCase(args[0])) return func_71530_a(args, "30", "60", "120", "0");
        return null;
    }

    /** Pure command dispatcher (also directly callable from headless unit tests). */
    static String[] execute(String[] args) {
        if (args == null || args.length == 0 || "toggle".equalsIgnoreCase(args[0])) {
            return SpikeProf.toggle();
        }
        String sub = args[0];
        if ("on".equalsIgnoreCase(sub)) {
            int seconds = SpikeProf.DEFAULT_SECONDS;
            if (args.length >= 2) {
                try {
                    seconds = Integer.parseInt(args[1]);
                } catch (NumberFormatException e) {
                    return new String[] {
                            "[Cesium Spikes] Invalid duration '" + args[1] + "'. Usage: /cesiumspikes on [seconds]"
                    };
                }
                if (seconds < 0) {
                    return new String[] {
                            "[Cesium Spikes] Duration must be >= 0 (0 = manual off)."
                    };
                }
            }
            return SpikeProf.start(seconds);
        }
        if ("off".equalsIgnoreCase(sub)) {
            return SpikeProf.stop();
        }
        if ("status".equalsIgnoreCase(sub)) {
            return SpikeProf.status();
        }
        return new String[] {
                "[Cesium Spikes] Usage: /cesiumspikes [toggle|on [seconds]|off|status]"
        };
    }
}
