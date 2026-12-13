// XNet insert stats per destination (GT pipes, drawers, other inventories) and per item.
//
// Install: copy this file to the server's groovy/postInit/ folder and run /gs reload
// (or restart). Needs an XNet jar from branch feature/inventory-handlers (it uses
// mcjty.xnet.apiimpl.items.inventory.InsertDebugStats).
//
// Usage (in game or from the server console), as many times as you like:
//   /xnetpipestats start                      turn collection on (cheap counters only while on)
//   /xnetpipestats reset                      clear the collected numbers
//   /xnetpipestats dump [top] [items] [type]  top destinations by calls that did NOT skip
//                                             type: gregtech_pipe (default), storagedrawers, generic,
//                                                   fluid_pipe (SuSy tankless pipes, with their routes),
//                                                   fluid (other fluid destinations), all
//   /xnetpipestats stop                       turn collection off (numbers are kept until reset)
//   /xnetpipestats status                     on/off + always-on counters of the handlers
//
// "noSkip"  = simulated inserts that really ran (gtNative = GT's own ItemNetHandler code,
//             routeTable = XNet's cached copy of it, other = non-pipe destination)
// "skip"    = simulated inserts avoided by XNet (negCache = channel negative cache,
//             precheck = destination handler said it cannot accept the item)

import mcjty.xnet.apiimpl.items.ItemChannelSettings
import mcjty.xnet.apiimpl.fluids.FluidChannelSettings
import mcjty.xnet.apiimpl.items.inventory.FluidFilters
import mcjty.xnet.apiimpl.items.inventory.InsertDebugStats
import mcjty.xnet.apiimpl.items.inventory.InventoryHandlerRegistry
import com.cleanroommc.groovyscript.compat.vanilla.VanillaModule

VanillaModule.INSTANCE.command.registerCommand('xnetpipestats', '/xnetpipestats start|stop|reset|dump [top] [items] [type]|status', { server, sender, args ->
    String sub = args.length > 0 ? args[0].toLowerCase() : 'dump'
    switch (sub) {
        case 'start':
            InsertDebugStats.setEnabled(true)
            sender.sendMessage('XNet insert stats: ON')
            break
        case 'stop':
            InsertDebugStats.setEnabled(false)
            sender.sendMessage('XNet insert stats: OFF (data kept, use reset to clear)')
            break
        case 'reset':
            InsertDebugStats.reset()
            sender.sendMessage('XNet insert stats: reset')
            break
        case 'status':
            sender.sendMessage('XNet insert stats: ' + (InsertDebugStats.isEnabled() ? 'ON' : 'OFF'))
            sender.sendMessage('XNet items sim=' + ItemChannelSettings.SIMULATE_CALLS.get() +
                    ' checks=' + ItemChannelSettings.CONSUMER_CHECKS.get() +
                    ' negSkips=' + ItemChannelSettings.CACHE_SKIPS.get() +
                    ' typeFilterSkips=' + ItemChannelSettings.TYPE_FILTER_SKIPS.get() +
                    ' precheckSkips=' + ItemChannelSettings.DRAWER_SKIP_HITS.get() +
                    ' gtPipeSim=' + ItemChannelSettings.GT_PIPE_SIMULATES.get() +
                    ' drawerSim=' + ItemChannelSettings.DRAWER_SIMULATES.get() +
                    ' otherSim=' + ItemChannelSettings.NORMAL_SIMULATES.get() +
                    ' simIns=' + ItemChannelSettings.SIMULATED_INSERTS.get() +
                    ' realIns=' + ItemChannelSettings.REAL_INSERTS.get())
            sender.sendMessage('Handlers: ' + InventoryHandlerRegistry.stats())
            sender.sendMessage('XNet fluids sim=' + FluidChannelSettings.FLUID_SIMULATE_CALLS.get() +
                    ' checks=' + FluidChannelSettings.FLUID_CONSUMER_CHECKS.get() +
                    ' negSkips=' + FluidChannelSettings.FLUID_CACHE_SKIPS.get() +
                    ' typeSkips=' + FluidChannelSettings.FLUID_TYPE_SKIPS.get() +
                    ' roomSkips=' + FluidChannelSettings.FLUID_ROOM_SKIPS.get() +
                    ' pipeSim=' + FluidChannelSettings.FLUID_PIPE_SIMULATES.get() +
                    ' otherSim=' + FluidChannelSettings.FLUID_OTHER_SIMULATES.get() +
                    ' simFills=' + FluidChannelSettings.FLUID_SIMULATED_FILLS.get() +
                    ' realFills=' + FluidChannelSettings.FLUID_REAL_FILLS.get() +
                    ' handlerHits=' + FluidChannelSettings.FLUID_HANDLER_CACHE_HITS.get() +
                    ' handlerMisses=' + FluidChannelSettings.FLUID_HANDLER_CACHE_MISSES.get())
            sender.sendMessage(FluidFilters.stats())
            break
        case 'dump':
            int top = args.length > 1 ? Integer.parseInt(args[1]) : 10
            int items = args.length > 2 ? Integer.parseInt(args[2]) : 5
            String type = args.length > 3 ? args[3] : 'gregtech_pipe'
            for (String line : InsertDebugStats.dump(top, items, type)) {
                sender.sendMessage(line)
            }
            if (!InsertDebugStats.isEnabled()) {
                sender.sendMessage('(collection is OFF: /xnetpipestats start)')
            }
            break
        default:
            sender.sendMessage('/xnetpipestats start|stop|reset|dump [top] [items] [type]|status')
    }
})
