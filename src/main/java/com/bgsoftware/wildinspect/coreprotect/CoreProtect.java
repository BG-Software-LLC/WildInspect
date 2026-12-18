package com.bgsoftware.wildinspect.coreprotect;

import com.bgsoftware.wildinspect.Locale;
import com.bgsoftware.wildinspect.WildInspectPlugin;
import com.bgsoftware.wildinspect.coreprotect.lookup.DataResultLine;
import com.bgsoftware.wildinspect.coreprotect.lookup.FooterResultLine;
import com.bgsoftware.wildinspect.coreprotect.lookup.HeaderResultLine;
import com.bgsoftware.wildinspect.coreprotect.lookup.LookupResultLine;
import com.bgsoftware.wildinspect.coreprotect.lookup.NoDataResultLine;
import com.bgsoftware.wildinspect.hooks.ClaimsProvider;
import com.bgsoftware.wildinspect.scheduler.Scheduler;
import com.bgsoftware.wildinspect.utils.InspectPlayers;
import com.bgsoftware.wildinspect.utils.StringUtils;
import org.bukkit.Bukkit;
import org.bukkit.Location;
import org.bukkit.block.Block;
import org.bukkit.block.BlockState;
import org.bukkit.block.Chest;
import org.bukkit.block.DoubleChest;
import org.bukkit.entity.Player;
import org.bukkit.inventory.InventoryHolder;

import java.sql.Connection;
import java.sql.SQLException;
import java.sql.Statement;
import java.text.DecimalFormat;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.TimeUnit;

public final class CoreProtect {

    private static final long CONNECTION_TIMEOUT = 5000;

    private final Map<UUID, Long> waitingLookups = new ConcurrentHashMap<>();

    private final WildInspectPlugin plugin;
    private CoreProtectProvider coreProtectProvider;

    public CoreProtect(WildInspectPlugin plugin) {
        this.plugin = plugin;
        refreshProvider();
    }

    public void refreshProvider() {
        this.coreProtectProvider = loadCoreProtectProvider();
    }

    public void performLookup(LookupType type, Player player, Block block, int page) {
        ClaimsProvider.ClaimPlugin claimPlugin = plugin.getHooksHandler().getRegionAt(player, block.getLocation());

        if (claimPlugin == ClaimsProvider.ClaimPlugin.NONE) {
            Locale.NOT_INSIDE_CLAIM.send(player);
            return;
        }

        if (!plugin.getHooksHandler().hasRole(claimPlugin, player, block.getLocation(), plugin.getSettings().requiredRoles)) {
            Locale.REQUIRED_ROLE.send(player, StringUtils.format(plugin.getSettings().requiredRoles));
            return;
        }

        if (InspectPlayers.isCooldown(player)) {
            DecimalFormat df = new DecimalFormat();
            df.setMaximumFractionDigits(2);
            Locale.COOLDOWN.send(player, df.format(InspectPlayers.getTimeLeft(player) / 1000));
            return;
        }

        if (plugin.getSettings().cooldown != -1)
            InspectPlayers.setCooldown(player);

        InspectPlayers.setBlock(player, block);

        if (plugin.getSettings().historyLimitPage < page) {
            Locale.LIMIT_REACH.send(player);
            return;
        }

        BlockState blockState = block.getState();
        Location containerLocation = getContainerLocation(blockState);

        List<String> operators = new ArrayList<>();
        Bukkit.getServer().getOperators().forEach(operator -> operators.add(operator.getName()));

        long startTime = System.currentTimeMillis();

        Scheduler.runTaskAsync(() ->
                performDatabaseLookup(type, player, block, blockState, containerLocation, page, operators, startTime));
    }

    private void performDatabaseLookup(LookupType type, Player player, Block block, BlockState blockState,
                                       Location containerLocation, int page, List<String> ignoredPlayers,
                                       long startTime) {
        try (Connection connection = this.coreProtectProvider.getConnection()) {
            if (connection == null) {
                // Only one lookup of a player can wait for a connection.
                Long waitingLookup = waitingLookups.putIfAbsent(player.getUniqueId(), startTime);
                if ((waitingLookup == null || waitingLookup == startTime) &&
                        System.currentTimeMillis() - startTime < CONNECTION_TIMEOUT) {
                    Scheduler.runTaskAsync(() -> performDatabaseLookup(
                            type, player, block, blockState, containerLocation, page, ignoredPlayers, startTime), 20L);
                } else {
                    waitingLookups.remove(player.getUniqueId(), startTime);
                    Locale.DATABASE_BUSY.send(player);
                }
                return;
            }

            waitingLookups.remove(player.getUniqueId(), startTime);

            List<LookupResultLine> resultLines;
            int maxPage;

            try (Statement statement = connection.createStatement()) {
                maxPage = getMaxPage(statement, type, player, block, blockState, containerLocation);

                if (page > 1 && maxPage <= page) {
                    Locale.LIMIT_REACH.send(player);
                    return;
                }

                switch (type) {
                    case INTERACTION_LOOKUP:
                        resultLines = this.coreProtectProvider.performInteractLookup(statement, player, block, page);
                        break;
                    case BLOCK_LOOKUP:
                        resultLines = this.coreProtectProvider.performBlockLookup(statement, player, blockState, page);
                        break;
                    case CHEST_TRANSACTIONS:
                        resultLines = this.coreProtectProvider.performChestLookup(statement, player, containerLocation, page);
                        break;
                    default:
                        return;
                }
            }

            StringBuilder message = new StringBuilder();
            boolean hasAnyData = false;

            for (LookupResultLine line : resultLines) {
                switch (line.getType()) {
                    case NO_DATA: {
                        NoDataResultLine noDataResultLine = (NoDataResultLine) line;
                        NoDataResultLine.InteractionType interactionType = noDataResultLine.getInteractionType();
                        switch (interactionType) {
                            case PLAYER_INTERACTIONS:
                                appendLine(message, Locale.NO_BLOCK_INTERACTIONS.getMessage());
                                hasAnyData = true;
                                break;
                            case BLOCK_DATA:
                                appendLine(message, Locale.NO_BLOCK_DATA.getMessage());
                                hasAnyData = true;
                                break;
                            case CONTAINER_TRANSACTIONS:
                                appendLine(message, Locale.NO_CONTAINER_TRANSACTIONS.getMessage());
                                hasAnyData = true;
                                break;
                        }
                        break;
                    }
                    case HEADER: {
                        HeaderResultLine headerResultLine = (HeaderResultLine) line;
                        appendLine(message, Locale.INSPECT_DATA_HEADER.getMessage(
                                headerResultLine.getX(), headerResultLine.getY(), headerResultLine.getZ()));
                        break;
                    }
                    case DATA: {
                        DataResultLine dataResultLine = (DataResultLine) line;
                        if (plugin.getSettings().hideOps && ignoredPlayers.contains(dataResultLine.getPlayerName()))
                            continue;

                        long days = TimeUnit.MILLISECONDS.toDays(
                                System.currentTimeMillis() - dataResultLine.getDate().getTime());
                        if (plugin.getSettings().historyLimitDate < days)
                            continue;

                        hasAnyData = true;
                        appendLine(message, Locale.INSPECT_DATA_ROW.getMessage(
                                dataResultLine.getTimeSinceAction(), dataResultLine.getPlayerName(),
                                dataResultLine.getAction(), dataResultLine.getBlockAction()));

                        break;
                    }
                    case FOOTER: {
                        FooterResultLine footerResultLine = (FooterResultLine) line;
                        int pagesAmount = Math.min(maxPage - 1, plugin.getSettings().historyLimitPage);
                        if (pagesAmount > 1 && page < maxPage && Locale.INSPECT_DATA_FOOTER.getMessage() != null)
                            hasAnyData = true;

                        appendLine(message, Locale.INSPECT_DATA_FOOTER.getMessage(
                                Math.max(footerResultLine.getPage(), 1), pagesAmount));
                        break;
                    }
                }
            }

            if (!hasAnyData)
                Locale.NO_BLOCK_DATA.send(player);
            else if (message.length() > 0)
                player.sendMessage(message.substring(1));
        } catch (SQLException ex) {
            ex.printStackTrace();
        }
    }

    private static void appendLine(StringBuilder message, String line) {
        if (line != null)
            message.append("\n").append(line);
    }

    private int getMaxPage(Statement statement, LookupType type, Player player, Block block, BlockState blockState,
                           Location containerLocation) {
        List<LookupResultLine> resultLines;

        int lastPage = 0;
        int pagesLimit = plugin.getSettings().historyLimitPage;
        int page = 1;

        // Rows are sorted from newest to oldest, so pages with data never come after a page without any.
        while (lastPage < pagesLimit) {
            switch (type) {
                case INTERACTION_LOOKUP:
                    resultLines = this.coreProtectProvider.performInteractLookup(statement, player, block, page);
                    break;
                case BLOCK_LOOKUP:
                    resultLines = this.coreProtectProvider.performBlockLookup(statement, player, blockState, page);
                    break;
                case CHEST_TRANSACTIONS:
                    resultLines = this.coreProtectProvider.performChestLookup(statement, player, containerLocation, page);
                    break;
                default:
                    return 0;
            }

            boolean hasAnyData = false;

            for (LookupResultLine line : resultLines) {
                if (line.getType() == LookupResultLine.Type.HEADER) {
                    // Only pages with rows have a header, even when none of the rows can be parsed.
                    hasAnyData = true;
                } else if (line.getType() == LookupResultLine.Type.DATA) {
                    DataResultLine dataResultLine = (DataResultLine) line;
                    long days = TimeUnit.MILLISECONDS.toDays(
                            System.currentTimeMillis() - dataResultLine.getDate().getTime());
                    hasAnyData = plugin.getSettings().historyLimitDate >= days;
                    if (hasAnyData)
                        break;
                }
            }

            if (hasAnyData) {
                lastPage = page;
            } else {
                pagesLimit = page - 1;
            }

            // Doubles the page until the first empty one, and then searches between the two.
            page = lastPage + Math.min(lastPage, (pagesLimit - lastPage + 1) / 2);
        }

        return lastPage + 1;
    }

    private static Location getContainerLocation(BlockState blockState) {
        if (blockState instanceof Chest) {
            InventoryHolder inventoryHolder = ((Chest) blockState).getInventory().getHolder();
            // The center of both halves, where CoreProtect logs the transactions of double chests.
            if (inventoryHolder instanceof DoubleChest)
                return ((DoubleChest) inventoryHolder).getLocation();
        }

        return blockState.getLocation();
    }

    private static CoreProtectProvider loadCoreProtectProvider() {
        if (!Bukkit.getPluginManager().isPluginEnabled("CoreProtect"))
            throw new RuntimeException("CoreProtect is disabled, check the console for its errors.");

        String[] fullVersion = Bukkit.getPluginManager().getPlugin("CoreProtect")
                .getDescription().getVersion().split("\\.");
        String version = fullVersion[0];
        if (version.equals("2"))
            version = fullVersion[1];

        Throwable hookError = null;

        try {
            CoreProtectVersion coreProtectVersion = CoreProtectVersion.valueOf("CORE_PROTECT_" + version);

            for (String supportedVersion : coreProtectVersion.getSupportedVersions()) {
                try {
                    Class<?> coreProtectProviderClass = Class.forName(
                            "com.bgsoftware.wildinspect.coreprotect.CoreProtect" + supportedVersion);
                    return (CoreProtectProvider) coreProtectProviderClass.newInstance();
                } catch (Throwable error) {
                    hookError = error;
                }
            }

        } catch (Throwable ignored) {
        }

        if (hookError != null)
            throw new RuntimeException("Failed to load the hook for CoreProtect " + version, hookError);

        throw new RuntimeException("CoreProtect version is not supported: " + version);
    }

}
