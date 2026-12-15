package mcjty.xnet.commands;

import mcjty.xnet.audit.AuditTracker;
import mcjty.xnet.audit.TransferAudit;
import net.minecraft.command.CommandBase;
import net.minecraft.command.CommandException;
import net.minecraft.command.ICommandSender;
import net.minecraft.entity.player.EntityPlayerMP;
import net.minecraft.server.MinecraftServer;
import net.minecraft.util.math.BlockPos;
import net.minecraft.util.text.TextComponentString;

import javax.annotation.Nullable;
import java.util.Collections;
import java.util.List;
import java.util.UUID;

/**
 * /xnetaudit: conservation test for a closed XNet rig (see AuditTracker) and the always-on
 * void tripwire of the real transfer (see TransferAudit).
 */
public class CommandAudit extends CommandBase {

    private static final String USAGE = "/xnetaudit area <x1> <y1> <z1> <x2> <y2> <z2> | start [ticks] | stop | status | list"
            + " | baseline | rebase | tripwire [reset]";

    @Override
    public String getName() {
        return "xnetaudit";
    }

    @Override
    public String getUsage(ICommandSender sender) {
        return USAGE;
    }

    @Override
    public int getRequiredPermissionLevel() {
        return 2;
    }

    @Override
    public void execute(MinecraftServer server, ICommandSender sender, String[] args) throws CommandException {
        AuditTracker audit = AuditTracker.get();
        String sub = args.length > 0 ? args[0].toLowerCase() : "status";
        switch (sub) {
            case "area": {
                if (args.length < 7) {
                    say(sender, "/xnetaudit area <x1> <y1> <z1> <x2> <y2> <z2>  (~ works)");
                    return;
                }
                if (audit.isRunning()) {
                    say(sender, "Stop the running audit first");
                    return;
                }
                BlockPos a = parseBlockPos(sender, args, 1, false);
                BlockPos b = parseBlockPos(sender, args, 4, false);
                audit.setArea(sender.getEntityWorld().provider.getDimension(), a, b);
                say(sender, "Area: " + audit.areaString() + ". Check it with /xnetaudit list, then /xnetaudit start");
                return;
            }
            case "start": {
                int ticks = args.length > 1 ? parseInt(args[1], 1, 72000) : 20;
                UUID owner = sender instanceof EntityPlayerMP ? ((EntityPlayerMP) sender).getUniqueID() : null;
                String err = audit.start(ticks, owner);
                if (err != null) {
                    say(sender, err);
                    return;
                }
                for (String line : audit.report()) {
                    say(sender, line);
                }
                say(sender, "Audit running. Mismatches and tripwire hits are reported here as they happen.");
                return;
            }
            case "stop":
                audit.stop();
                for (String line : audit.report()) {
                    say(sender, line);
                }
                return;
            case "list":
                for (String line : audit.listBlocks()) {
                    say(sender, line);
                }
                return;
            case "baseline":
                for (String line : audit.baselineLines()) {
                    say(sender, line);
                }
                return;
            case "rebase": {
                String err = audit.rebase();
                say(sender, err != null ? err : "New baseline taken");
                return;
            }
            case "tripwire":
                if (args.length > 1 && "reset".equalsIgnoreCase(args[1])) {
                    TransferAudit.reset();
                    say(sender, "Tripwire counters cleared");
                    return;
                }
                say(sender, TransferAudit.summary());
                for (String line : TransferAudit.recent()) {
                    say(sender, line);
                }
                return;
            case "status":
            case "report":
                for (String line : audit.report()) {
                    say(sender, line);
                }
                return;
            default:
                say(sender, USAGE);
        }
    }

    @Override
    public List<String> getTabCompletions(MinecraftServer server, ICommandSender sender, String[] args, @Nullable BlockPos targetPos) {
        if (args.length == 1) {
            return getListOfStringsMatchingLastWord(args, "area", "start", "stop", "status", "list", "baseline", "rebase", "tripwire");
        }
        if ("area".equalsIgnoreCase(args[0]) && args.length <= 7) {
            return getTabCompletionCoordinate(args, args.length <= 4 ? 1 : 4, targetPos);
        }
        return Collections.emptyList();
    }

    private static void say(ICommandSender sender, String msg) {
        sender.sendMessage(new TextComponentString(msg));
    }
}
