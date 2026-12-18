package com.bgsoftware.wildinspect.coreprotect;

import com.bgsoftware.wildinspect.coreprotect.lookup.DataResultLine;
import com.bgsoftware.wildinspect.coreprotect.lookup.FooterResultLine;
import com.bgsoftware.wildinspect.coreprotect.lookup.HeaderResultLine;
import com.bgsoftware.wildinspect.coreprotect.lookup.LookupResultLine;
import com.bgsoftware.wildinspect.coreprotect.lookup.NoDataResultLine;
import net.coreprotect.database.Database;
import net.coreprotect.database.lookup.BlockLookup;
import net.coreprotect.database.lookup.ChestTransactionLookup;
import net.coreprotect.database.lookup.InteractionLookup;
import net.coreprotect.language.Phrase;
import org.bukkit.ChatColor;
import org.bukkit.Location;
import org.bukkit.block.Block;
import org.bukkit.block.BlockState;
import org.bukkit.entity.Player;

import javax.annotation.Nullable;
import java.sql.Connection;
import java.sql.Statement;
import java.text.ParseException;
import java.text.SimpleDateFormat;
import java.util.Collections;
import java.util.HashMap;
import java.util.LinkedList;
import java.util.List;
import java.util.Map;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

public class CoreProtect22 implements CoreProtectProvider {

    private static final String COREPROTECT_COLOR = ChatColor.translateAlternateColorCodes('&', "&x&3&1&b&0&e&8");

    private static final ThreadLocal<SimpleDateFormat> DATE_FORMAT = ThreadLocal.withInitial(
            () -> new SimpleDateFormat("yyyy-MM-dd HH:mm:ss z"));

    private static final Pattern SELECTOR_PATTERN = Pattern.compile("\\{(.*\\|.*)}");

    private final Pattern NO_DATA_PATTERN = Pattern.compile(
            Pattern.quote(Phrase.build(Phrase.NO_DATA, "{0}")).replace("{0}", "\\E(.*?)\\Q"));
    private final Pattern NO_DATA_LOCATION_PATTERN = Pattern.compile(
            SELECTOR_PATTERN.matcher(Pattern.quote(Phrase.NO_DATA_LOCATION.getTranslatedPhrase()))
                    .replaceAll("\\\\E(.*?)\\\\Q"));
    private final Pattern HEADER_PATTERN = Pattern.compile(
            ChatColor.GRAY + "\\(x(.*?)/y(.*?)/z(.*?)\\)");
    private final Pattern DATA_PATTERN = Pattern.compile(
            "<COMPONENT>POPUP\\|" +
                    ChatColor.GRAY + "(.*?)\\|" +
                    ChatColor.GRAY + "(.*?)</COMPONENT> " +
                    "(" + ChatColor.RED + "-|" + ChatColor.GREEN + "\\+|" + ChatColor.WHITE + "-) " +
                    COREPROTECT_COLOR + "(?:" + ChatColor.STRIKETHROUGH + ")?(.*?)" +
                    ChatColor.WHITE + "(" + ChatColor.STRIKETHROUGH + "|) (.*?) " +
                    COREPROTECT_COLOR + "(.*?)" +
                    ChatColor.WHITE);
    private final Pattern FOOTER_PATTERN =
            Pattern.compile("^(?=.*<COMPONENT>COMMAND\\|/).*?" + Pattern.quote(Phrase.build(Phrase.LOOKUP_PAGE, "{0}"))
                    .replace("{0}", "\\E" + ChatColor.WHITE + "(\\d+)/\\d+\\Q"));

    private final Map<String, NoDataResultLine.InteractionType> interactionTypeMap = new HashMap<>();

    public CoreProtect22() {
        loadInteractionAliases();
    }

    @Nullable
    @Override
    public Connection getConnection() {
        return Database.getConnection(true);
    }

    @Override
    public List<LookupResultLine> performInteractLookup(Statement statement, Player player, Block block, int page) {
        String results = InteractionLookup.performLookup(null, statement, block, player, 0, page, 7);
        return parseResults(reorderRows(results, Phrase.LOOKUP_INTERACTION));
    }

    @Override
    public List<LookupResultLine> performBlockLookup(Statement statement, Player player, BlockState blockState, int page) {
        String results = BlockLookup.performLookup(null, statement, blockState, player, 0, page, 7);
        return parseResults(reorderRows(results, Phrase.LOOKUP_BLOCK));
    }

    @Override
    public List<LookupResultLine> performChestLookup(Statement statement, Player player, Location location, int page) {
        String results = String.join("\n", ChestTransactionLookup.performLookup(null, statement, location, player, page, 7, false));
        // Items with metadata have a tooltip, which may contain line breaks. Only the name of the item is kept.
        results = results.replaceAll("(?s)(?<!\n)<COMPONENT>POPUP\\|.*?\\|(" + COREPROTECT_COLOR + "[^|]*?)</COMPONENT>", "$1");
        return parseResults(reorderRows(results, Phrase.LOOKUP_CONTAINER));
    }

    private List<LookupResultLine> parseResults(String results) {
        List<LookupResultLine> parsedResults = new LinkedList<>();

        Matcher matcher;
        for (String line : results.split("\n")) {
            // Only the first line can be a header or a no-data line, the next ones may contain names of items.
            if (parsedResults.isEmpty() && NO_DATA_PATTERN.matcher(line).find()) {
                parsedResults.add(new NoDataResultLine(NoDataResultLine.InteractionType.BLOCK_DATA));
            } else if (parsedResults.isEmpty() && (matcher = NO_DATA_LOCATION_PATTERN.matcher(line)).find()) {
                NoDataResultLine.InteractionType interactionType = matcher.groupCount() == 0 ? null :
                        this.interactionTypeMap.get(matcher.group(1));
                if (interactionType != null)
                    parsedResults.add(new NoDataResultLine(interactionType));
            } else if (parsedResults.isEmpty() && (matcher = HEADER_PATTERN.matcher(line)).find()) {
                int x = Integer.parseInt(matcher.group(1));
                int y = Integer.parseInt(matcher.group(2));
                int z = Integer.parseInt(matcher.group(3));
                parsedResults.add(new HeaderResultLine(x, y, z));
            } else if ((matcher = DATA_PATTERN.matcher(line)).find()) {
                try {
                    parsedResults.add(new DataResultLine(DATE_FORMAT.get().parse(matcher.group(1)), matcher.group(2),
                            matcher.group(4), matcher.group(5) + matcher.group(6), matcher.group(7)));
                } catch (ParseException error) {
                    throw new RuntimeException(error);
                }
            } else if ((matcher = FOOTER_PATTERN.matcher(line)).find()) {
                int page = Integer.parseInt(matcher.group(1));
                parsedResults.add(new FooterResultLine(page));
            }
        }

        return parsedResults.isEmpty() ? Collections.emptyList() : parsedResults;
    }

    // Translated phrases can have another word order than "player action item", which DATA_PATTERN needs.
    private static String reorderRows(String results, Phrase phrase) {
        boolean container = phrase == Phrase.LOOKUP_CONTAINER;
        String text = phrase.getTranslatedPhrase();
        Matcher action = Pattern.compile("\\{([^{}]*\\|[^{}]*)}(\\p{L}*)").matcher(text);

        if (text.matches(container ? "\\{0} .*\\{1}.* \\{2}.*" : "\\{0} .* \\{1}.*") || !action.find())
            return results;

        String name = COREPROTECT_COLOR + "[^|]*?" + ChatColor.WHITE;
        String regex = Pattern.quote(text)
                .replace(action.group(), "\\E(?<action>(?:" + Pattern.quote(action.group(1)).replace("|", "\\E|\\Q") + ")" + action.group(2) + ")\\Q")
                .replace("{0}", "\\E(?<player>" + name + "(?:" + ChatColor.STRIKETHROUGH + ")?)\\Q")
                .replace(container ? "{2}" : "{1}", "\\E(?<item>" + name + ")\\Q")
                .replace("{1}", "\\E(?<amount>x\\d+)\\Q");

        try {
            return results.replaceAll(regex, "${player} ${action} " + (container ? "${amount} " : "") + "${item}");
        } catch (IllegalArgumentException error) {
            // A placeholder is missing or used twice
            return results;
        }
    }

    private void loadInteractionAliases() {
        Matcher matcher = SELECTOR_PATTERN.matcher(Phrase.NO_DATA_LOCATION.getTranslatedPhrase());

        if (matcher.find()) {
            String[] types = matcher.group(1).split("\\|");
            if (types.length >= 1) {
                this.interactionTypeMap.put(types[0], NoDataResultLine.InteractionType.BLOCK_DATA);
                if (types.length >= 2) {
                    this.interactionTypeMap.put(types[1], NoDataResultLine.InteractionType.CONTAINER_TRANSACTIONS);
                }
                if (types.length >= 3) {
                    this.interactionTypeMap.put(types[2], NoDataResultLine.InteractionType.PLAYER_INTERACTIONS);
                }
            }
        }

    }

}
