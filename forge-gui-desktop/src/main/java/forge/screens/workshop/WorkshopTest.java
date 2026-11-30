package forge.screens.workshop;

import java.io.File;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.Map;

import forge.card.GamePieceType;
import forge.deck.Deck;
import forge.game.Game;
import forge.game.GameRules;
import forge.game.GameType;
import forge.game.card.Card;
import forge.game.player.Player;
import forge.game.player.RegisteredPlayer;
import forge.game.replacement.ReplacementHandler;
import forge.game.zone.ZoneType;
import forge.gamemodes.match.HostedMatch;
import forge.gamemodes.puzzle.Puzzle;
import forge.gui.GuiBase;
import forge.gui.SOverlayUtils;
import forge.item.PaperCard;
import forge.localinstance.properties.ForgeConstants;
import forge.player.GamePlayerUtil;
import forge.util.FileSection;
import forge.util.FileUtil;

/**
 * The Workshop's test game: the scenario in workshop-test.pzl (a copy in the user's preferences folder overrides the
 * default) with the card being tested added to the human's hand. Nobody loses for drawing from an empty library, so
 * an opponent with no cards does nothing.
 */
public final class WorkshopTest {
    private static final String NO_DECKING_LOSS = "Event$ GameLoss | ActiveZones$ Command | ValidPlayer$ Player"
        + " | ValidLoseReason$ Milled | Layer$ CantHappen | Description$ Players don't lose the game for drawing from an empty library.";

    private WorkshopTest() { }

    public static void start(final PaperCard card) {
        final Puzzle scenario = new Puzzle(scenarioWith(card.getName()));

        // shown now, on the Swing thread: switching to the match screen hides it
        SOverlayUtils.startGameOverlay();
        SOverlayUtils.showOverlay();

        final HostedMatch hostedMatch = GuiBase.getInterface().hostMatch();
        hostedMatch.setStartGameHook(() -> {
            final Game game = hostedMatch.getGame();
            scenario.applyToGame(game);
            game.getAction().invoke(() -> addNoDeckingLoss(game));
            hostedMatch.refreshTitle();
        });

        final List<RegisteredPlayer> players = new ArrayList<>();
        final RegisteredPlayer human = new RegisteredPlayer(new Deck()).setPlayer(GamePlayerUtil.getGuiPlayer());
        human.setStartingHand(0);
        players.add(human);
        final RegisteredPlayer ai = new RegisteredPlayer(new Deck()).setPlayer(GamePlayerUtil.createAiPlayer());
        ai.setStartingHand(0);
        players.add(ai);

        final GameRules rules = new GameRules(GameType.Puzzle);
        rules.setGamesPerMatch(1);
        hostedMatch.startMatch(rules, null, players, human, GuiBase.getInterface().getNewGuiGame());
    }

    /** The scenario's sections, with the card added to the human's hand. */
    static Map<String, List<String>> scenarioWith(final String cardName) {
        final File user = new File(ForgeConstants.WORKSHOP_TEST_FILE.userPrefLoc);
        final Map<String, List<String>> sections = FileSection.parseSections(
            FileUtil.readFile(user.isFile() ? user.getPath() : ForgeConstants.WORKSHOP_TEST_FILE.defaultLoc));
        final List<String> state = new ArrayList<>();
        boolean added = false;
        for (final String line : sections.getOrDefault("state", List.of())) {
            if (line.toLowerCase(Locale.ROOT).startsWith("humanhand=")) {
                final String hand = line.substring("humanhand=".length()).trim();
                state.add("humanhand=" + cardName + (hand.isEmpty() ? "" : "; " + hand));
                added = true;
            } else {
                state.add(line);
            }
        }
        if (!added) {
            state.add("humanhand=" + cardName);
        }
        sections.put("state", state);
        return sections;
    }

    private static void addNoDeckingLoss(final Game game) {
        final Player human = game.getPlayers().stream().filter(p -> p.getController().isGuiPlayer()).findFirst().orElse(null);
        if (human == null) {
            return;
        }
        final Card effect = new Card(game.nextCardId(), game);
        effect.setOwner(human);
        effect.setImageKey("t:puzzle");
        effect.setName("Workshop Test");
        effect.setGamePieceType(GamePieceType.EFFECT);
        effect.setOracleText("Players don't lose the game for drawing from an empty library.");
        effect.addReplacementEffect(ReplacementHandler.parseReplacement(NO_DECKING_LOSS, effect, true));
        human.getZone(ZoneType.Command).add(effect);
    }
}
