package forge.gamemodes.quest;

import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Set;

import forge.deck.Deck;
import forge.game.GameFormat;
import forge.gamemodes.quest.data.DeckConstructionRules;
import forge.gamemodes.quest.data.GameFormatQuest;
import forge.gamemodes.quest.data.QuestPreferences;
import forge.gamemodes.quest.data.QuestPreferences.QPref;
import forge.item.PaperCard;
import forge.item.PreconDeck;
import forge.localinstance.properties.ForgeConstants;
import forge.model.FModel;
import forge.util.FileUtil;
import forge.util.Localizer;

/** Starts a quest from the choices of a new-quest screen. */
public final class NewQuestRules {
    public static final String COMMANDER_WORLD = "Random Commander";
    /** Too powerful to start with. They can be unlocked later for a high price. */
    private static final Set<String> UNSELECTABLE_SETS = Set.of("LEA", "LEB", "MBP", "VAN", "PMOA", "ARC", "PC2");

    /**
     * deck is the starting deck of a Precon, DraftDeck, SealedDeck or Cube pool. A Casual pool or prize takes its format's sets, less the unselectable ones.
     * A null prizes gives the starting pool's sets as prizes.
     */
    public record Choices(String name, int difficulty, QuestMode mode, boolean commander, String world, StartingPoolType pool,
            GameFormat format, Deck deck, StartingPoolPreferences distribution, StartingPoolType prizes, GameFormat prizeFormat, boolean allowUnlocks) {
    }

    private NewQuestRules() {
    }

    /** The precons that need no wins, which a quest may start with. */
    public static List<String> startingPrecons() {
        final List<String> names = new ArrayList<>();
        for (final PreconDeck deck : QuestController.getPrecons()) {
            if (QuestController.getPreconDeals(deck).getMinWins() <= 0) {
                names.add(deck.getName());
            }
        }
        return names;
    }

    /** A Casual format's sets, less the unselectable ones. Empty for no format, which leaves the pool unrestricted. */
    public static List<String> casualSets(final GameFormat format) {
        final List<String> sets = new ArrayList<>();
        if (format != null) {
            for (final String code : format.getAllowedSetCodes()) {
                if (!UNSELECTABLE_SETS.contains(code)) {
                    sets.add(code);
                }
            }
        }
        return sets;
    }

    /** Why a quest cannot take this name, or null when it can. The name must already be cleaned. */
    public static String nameProblem(final String name) {
        if (name.isEmpty()) {
            return Localizer.getInstance().getMessage("lblQuestNameEmpty");
        }
        if (FileUtil.doesFileExist(ForgeConstants.QUEST_SAVE_DIR + name + ".dat")) {
            return Localizer.getInstance().getMessage("lblQuestExists");
        }
        return null;
    }

    /** Makes the quest, saves it and makes it the current one. Answers whether the player's set exclusions changed its starting deck. */
    public static boolean start(final Choices c) {
        final QuestWorld world = FModel.getWorlds().get(c.world());
        final GameFormat worldFormat = world == null ? null : world.getFormat();
        final Deck startingDeck = worldFormat == null ? c.deck() : null;
        final GameFormat startingFormat = worldFormat != null ? worldFormat : switch (c.pool()) {
            case Sanctioned -> c.format();
            case Casual, CustomFormat -> {
                final List<String> sets = casualSets(c.format());
                yield sets.isEmpty() ? null : new GameFormatQuest("Custom", sets, null);
            }
            default -> null;
        };

        final GameFormat prizes;
        if (c.prizes() == null) {
            prizes = startingFormat == null && startingDeck != null ? setsOf(startingDeck) : startingFormat;
        } else {
            prizes = switch (c.prizes()) {
                case Sanctioned -> c.prizeFormat();
                case Casual, CustomFormat -> {
                    final List<String> sets = casualSets(c.prizeFormat());
                    yield sets.isEmpty() ? null : new GameFormat("Custom Prizes", sets, null);
                }
                default -> null;
            };
        }

        final QuestController quest = FModel.getQuest();
        final boolean deckChanged = quest.newGame(c.name(), c.difficulty(), c.mode(), prizes, c.allowUnlocks(), startingDeck, startingFormat, c.world(),
                c.distribution(), c.commander() ? DeckConstructionRules.Commander : DeckConstructionRules.Default);
        quest.save();
        final QuestPreferences prefs = FModel.getQuestPreferences();
        prefs.setPref(QPref.CURRENT_QUEST, c.name() + ".dat");
        prefs.save();
        return deckChanged;
    }

    private static GameFormat setsOf(final Deck deck) {
        final Set<String> sets = new HashSet<>();
        for (final PaperCard card : deck.getAllCardsInASinglePool().toFlatList()) {
            sets.add(card.getEdition());
        }
        return new GameFormat("From deck", sets, null);
    }
}
