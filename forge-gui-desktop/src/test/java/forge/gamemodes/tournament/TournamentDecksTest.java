package forge.gamemodes.tournament;

import static org.testng.Assert.assertEquals;
import static org.testng.Assert.assertTrue;

import java.util.List;
import java.util.Set;

import org.testng.annotations.Test;

import com.google.gson.Gson;

import forge.ai.AITest;
import forge.deck.Deck;
import forge.deck.DeckSection;
import forge.game.GameType;
import forge.gamemodes.tournament.Tournament.BetweenRounds;

public class TournamentDecksTest extends AITest {
    @Test
    public void savedDecksKeepTheirCardsAndFormat() {
        initAndCreateGame();
        Deck deck = new Deck("Mine");
        deck.getMain().add("Runeclaw Bear", 2);
        deck.getMain().add("Forest", 3);
        deck.getOrCreate(DeckSection.Sideboard).add("Shock", 1);
        TournamentDecks decks = new TournamentDecks(GameType.CommanderDraft, Set.of(GameType.Commander), List.of(new Deck("Entered"), new Deck("Other")));
        assertTrue(decks.change(1, deck, BetweenRounds.FREE));

        Gson gson = new Gson();
        TournamentDecks.Saved saved = decks.save();
        TournamentDecks.Saved read = gson.fromJson(gson.toJson(saved), TournamentDecks.Saved.class);
        assertEquals(read, saved);
        TournamentDecks loaded = TournamentDecks.fromSaved(read);
        assertEquals(loaded.deck(0).getName(), "Entered");
        assertEquals(loaded.deck(1).getMain(), deck.getMain());
        assertEquals(loaded.deck(1).get(DeckSection.Sideboard), deck.get(DeckSection.Sideboard));
    }
}
