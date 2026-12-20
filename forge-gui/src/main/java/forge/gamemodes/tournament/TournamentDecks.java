package forge.gamemodes.tournament;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.function.IntFunction;
import java.util.function.IntToDoubleFunction;
import java.util.stream.Collectors;

import forge.LobbyPlayer;
import forge.deck.CardPool;
import forge.deck.Deck;
import forge.deck.DeckSection;
import forge.deck.io.DeckSerializer;
import forge.game.GameType;
import forge.game.player.RegisteredPlayer;
import forge.gamemodes.limited.LimitedDeckEvaluator;
import forge.gamemodes.tournament.Tournament.BetweenRounds;
import forge.util.FileSection;

/**
 * The decks a tournament's seats entered, and the decks changed between rounds. It keeps
 * copies of the decks, so editing a saved deck does not change them. Methods that use the decks are synchronized, as {@link Tournament}'s are.
 */
public final class TournamentDecks {
    /** The decks as kept between sessions, in the deck file's lines. changed holds each changed deck by its seat. */
    public record Saved(List<List<String>> entered, Map<Integer, List<String>> changed) { }

    private final List<Deck> entered;
    private final Map<Integer, Deck> changed;

    public TournamentDecks(final List<Deck> entered) {
        this(entered.stream().map(Deck::new).collect(Collectors.toList()), new HashMap<>());
    }

    private TournamentDecks(final List<Deck> entered, final Map<Integer, Deck> changed) {
        this.entered = entered;
        this.changed = changed;
    }

    public static TournamentDecks fromSaved(final Saved saved) {
        final Map<Integer, Deck> changed = new HashMap<>();
        saved.changed().forEach((seat, lines) -> changed.put(seat, fromLines(lines)));
        return new TournamentDecks(saved.entered().stream().map(TournamentDecks::fromLines).collect(Collectors.toList()), changed);
    }

    public synchronized Saved save() {
        return new Saved(entered.stream().map(TournamentDecks::lines).collect(Collectors.toList()),
                changed.entrySet().stream().collect(Collectors.toMap(Map.Entry::getKey, e -> lines(e.getValue()))));
    }

    private static Deck fromLines(final List<String> lines) {
        return DeckSerializer.fromSections(FileSection.parseSections(lines));
    }

    /** A deck as lines of a deck file. serializeDeck gives each section's cards as one string, which parseSections would read as one line. */
    private static List<String> lines(final Deck deck) {
        return Arrays.asList(String.join("\n", DeckSerializer.serializeDeck(deck)).split("\r?\n"));
    }

    public synchronized Deck deck(final int seat) {
        return changed.getOrDefault(seat, entered.get(seat));
    }

    /**
     * Gives a seat a changed deck for its next match, if between allows the change. With Sideboard only the deck and its
     * sideboard must hold the same cards as the deck entered, counted by name, so cards only move between them. Basic lands are not
     * counted, because a limited deck takes as many as it needs.
     */
    public synchronized boolean change(final int seat, final Deck deck, final BetweenRounds between) {
        final boolean allowed = switch (between) {
            case LOCKED -> false;
            case SIDEBOARD -> cardCounts(deck).equals(cardCounts(entered.get(seat)));
            case FREE -> true;
        };
        if (allowed) {
            changed.put(seat, new Deck(deck));
        }
        return allowed;
    }

    private static Map<String, Integer> cardCounts(final Deck deck) {
        final Map<String, Integer> counts = new HashMap<>();
        for (final DeckSection section : List.of(DeckSection.Main, DeckSection.Sideboard, DeckSection.Commander)) {
            final CardPool pool = deck.get(section);
            if (pool != null) {
                pool.forEach(e -> {
                    if (!e.getKey().getRules().getType().isBasicLand()) {
                        counts.merge(e.getKey().getName(), e.getValue(), Integer::sum);
                    }
                });
            }
        }
        return counts;
    }

    /** Each entrant's strength for a weighted result: the summed draft value of its seats' entered decks. */
    public IntToDoubleFunction strengths(final Tournament t) {
        return entrant -> strength(t.seats(entrant));
    }

    private synchronized double strength(final List<Integer> seats) {
        return seats.stream().mapToDouble(seat -> LimitedDeckEvaluator.getDeckDraftValue(entered.get(seat))).sum();
    }

    /**
     * The players of a match between entrants, each entrant's seats in turn, each seat with its entrant's place in entrants as its
     * team. format is the format's variants. playerOf gives each seat's player.
     */
    public List<RegisteredPlayer> players(final Tournament t, final List<Integer> entrants, final Set<GameType> format,
            final IntFunction<LobbyPlayer> playerOf) {
        final Set<GameType> variants = t.variants(format);
        final List<RegisteredPlayer> players = new ArrayList<>();
        for (int side = 0; side < entrants.size(); side++) {
            for (final int seat : t.seats(entrants.get(side))) {
                final Deck deck = deck(seat);
                final RegisteredPlayer p = variants.isEmpty() ? new RegisteredPlayer(deck)
                        : RegisteredPlayer.forVariants(2 * t.settings().shape().teamSize(), variants, deck, null, false, null, deck.get(DeckSection.Avatar));
                p.setPlayer(playerOf.apply(seat));
                p.setTeamNumber(side);
                players.add(p);
            }
        }
        return players;
    }
}
