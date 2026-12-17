package forge.ai;

import static org.testng.Assert.assertEquals;
import static org.testng.Assert.assertTrue;

import java.util.ArrayList;
import java.util.List;

import org.testng.annotations.Test;

import forge.deck.Deck;
import forge.game.Game;
import forge.game.GameEndReason;
import forge.game.GameRules;
import forge.game.GameType;
import forge.game.Match;
import forge.game.player.Player;
import forge.game.player.RegisteredPlayer;

public class MatchTeamTest extends AITest {
    @Test
    public void teamWinsMatchWithGamesWonByDifferentTeammates() {
        List<RegisteredPlayer> players = new ArrayList<>();
        for (int i = 0; i < 4; i++) {
            RegisteredPlayer p = new RegisteredPlayer(new Deck()).setPlayer(new LobbyPlayerAi("P" + i, null));
            p.setTeamNumber(i / 2);
            players.add(p);
        }
        GameRules rules = new GameRules(GameType.Constructed);
        rules.setGamesPerMatch(3);
        Match match = new Match(rules, players, "Test");
        // Team 0 wins both games, the first by P0 alone and the second by P1 alone
        for (int winner = 0; winner < 2; winner++) {
            Game game = match.createGame();
            for (Player p : game.getPlayers()) {
                if (p.getRegisteredPlayer() != players.get(winner)) {
                    p.concede();
                }
            }
            game.setGameOver(GameEndReason.AllOpposingTeamsLost);
        }
        assertTrue(match.isMatchOver());
        assertEquals(match.getGamesWonBy(players.get(0).getPlayer()), 2);
    }
}
