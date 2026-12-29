package forge.player;

import com.google.common.eventbus.Subscribe;
import forge.ai.LobbyPlayerAi;
import forge.game.GameEndReason;
import forge.game.event.GameEventGameOutcome;
import forge.game.player.Player;
import forge.gamemodes.match.AbstractGuiGame;
import forge.gamemodes.match.DrawOfferCoordinator;
import forge.gamemodes.match.NextGameDecision;
import forge.gamemodes.match.input.InputConfirm;
import forge.gamemodes.match.input.InputSelectEntitiesFromList;
import forge.gamemodes.match.input.InputSynchronized;
import forge.gui.GuiBase;
import forge.gui.events.UiEventNextGameDecision;
import forge.gui.interfaces.FakeGuiGame;
import forge.gui.interfaces.IGuiBase;
import org.mockito.Mockito;
import org.testng.annotations.AfterClass;
import org.testng.annotations.BeforeClass;
import org.testng.annotations.Test;

import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.CopyOnWriteArrayList;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.anyBoolean;
import static org.mockito.ArgumentMatchers.anyString;

public class ConcedeShould {

    private IGuiBase previousGuiBase;

    @BeforeClass
    public void setGuiBase() {
        previousGuiBase = GuiBase.getInterface();
        GuiBase.setInterface(Mockito.mock(IGuiBase.class));
    }

    @AfterClass
    public void restoreGuiBase() {
        GuiBase.setInterface(previousGuiBase);
    }

    @Test
    public void letTheGameGoOnWhenTheConcedingPlayerHasAPromptOpen() throws InterruptedException {
        HumanControlledGame g = new HumanControlledGame(new LobbyPlayerAi("AI 1", null), new LobbyPlayerAi("AI 2", null));
        Thread engine = waitAtAPrompt(g.controller);

        g.controller.concede();

        engine.join(5000);
        assertThat(engine.isAlive()).isFalse();
        assertThat(g.game.isGameOver()).isFalse();
    }

    @Test
    public void leaveThePromptOfThePlayerInControlOpen() {
        HumanControlledGame g = new HumanControlledGame(HumanControlledGame.lobbyPlayer("Controlling"), new LobbyPlayerAi("AI", null));
        PlayerControllerHuman inControl = (PlayerControllerHuman) g.opponent.getController();
        inControl.setGui(new FakeGuiGame().asGui());
        g.human.addController(1, g.opponent);
        inControl.getInputQueue().setInput(new InputConfirm(inControl, "", "", "", true));

        g.controller.concede();
        g.game.getEndRequests().apply();

        assertThat(inControl.getInputQueue().getInput()).isNotNull();
    }

    @Test
    public void makeAMandatoryChoiceForThePlayerWhoLeft() {
        HumanControlledGame g = new HumanControlledGame(new LobbyPlayerAi("AI 1", null), new LobbyPlayerAi("AI 2", null));
        InputSelectEntitiesFromList<Player> choice = new InputSelectEntitiesFromList<>(g.controller, 1, 1, g.game.getPlayers());

        g.controller.concede();
        g.game.getEndRequests().apply();
        choice.showAndWait();

        assertThat(choice.getFirstSelected()).isNotNull();
    }

    @Test
    public void letThePlayerWatchTheRemainingAiPlayersAndEndTheGameWhenTheyLeave() throws InterruptedException {
        HumanControlledGame g = new HumanControlledGame(new LobbyPlayerAi("AI 1", null), new LobbyPlayerAi("AI 2", null));
        AbstractGuiGame gui = guiFor(g);
        List<NextGameDecision> decisions = new ArrayList<>();
        g.game.getMatch().subscribeToEvents(new Object() {
            @Subscribe
            public void receive(final UiEventNextGameDecision event) {
                decisions.add(event.decision());
            }
        });

        onGameThread(gui::concede);
        g.game.getEndRequests().apply();

        assertThat(decisions).isEmpty();
        assertThat(g.game.isGameOver()).isFalse();

        onGameThread(gui::concede);
        g.game.getEndRequests().apply();

        assertThat(g.game.isGameOver()).isTrue();
        assertThat(g.game.getOutcome().getWinCondition()).isEqualTo(GameEndReason.AllHumansLost);
    }

    @Test
    public void releaseAWaitingRemotePlayerWhenTheHostLeaves() throws InterruptedException {
        HumanControlledGame g = new HumanControlledGame(HumanControlledGame.lobbyPlayer("Remote"), new LobbyPlayerAi("AI", null));
        AbstractGuiGame gui = guiFor(g);
        gui.setNetGame();
        PlayerControllerHuman remote = (PlayerControllerHuman) g.opponent.getController();
        // The input proxy would show the prompt through a GUI this test does not have
        remote.getInputQueue().deleteObservers();
        InputSynchronized remotePrompt = Mockito.mock(InputSynchronized.class);
        remote.getInputQueue().setInput(remotePrompt);

        onGameThread(gui::concede);
        g.game.getEndRequests().apply();

        assertThat(g.game.isGameOver()).isFalse();

        onGameThread(gui::concede);
        g.game.getEndRequests().apply();

        assertThat(g.game.isGameOver()).isTrue();
        Mockito.verify(remotePrompt).relaseLatchWhenGameIsOver();
    }

    @Test
    public void endTheGameOnTheThreadThatWaitsAtTheOpponentsPrompt() throws InterruptedException {
        HumanControlledGame g = new HumanControlledGame();

        assertThat(threadsThatEnd(g, g.controller::concede)).containsExactly("Game-prompt");
    }

    @Test
    public void leaveAnAgreedDrawToTheThreadThatWaitsAtAPrompt() throws InterruptedException {
        HumanControlledGame g = new HumanControlledGame();

        assertThat(threadsThatEnd(g, () -> {
            DrawOfferCoordinator.offer(g.game, g.human);
            DrawOfferCoordinator.respond(g.game, g.opponent, true);
        })).containsExactly("Game-prompt");
        assertThat(g.game.getOutcome().getWinCondition()).isEqualTo(GameEndReason.Draw);
    }

    @Test
    public void giveTheWinToTheSecondSeatWhenOnePressConcedesBoth() {
        HumanControlledGame g = new HumanControlledGame();

        g.controller.concede();
        ((PlayerControllerHuman) g.opponent.getController()).concede();
        g.game.getEndRequests().apply();

        assertThat(g.game.getOutcome().isWinner(g.opponent.getRegisteredPlayer())).isTrue();
    }

    /** Runs the action while the opponent has a prompt open, and names each thread that ended the game. */
    private static List<String> threadsThatEnd(final HumanControlledGame g, final Runnable action) throws InterruptedException {
        List<String> threads = new CopyOnWriteArrayList<>();
        g.game.subscribeToEvents(new Object() {
            @Subscribe
            public void receive(final GameEventGameOutcome event) {
                threads.add(Thread.currentThread().getName());
            }
        });
        PlayerControllerHuman opponent = (PlayerControllerHuman) g.opponent.getController();
        opponent.setGui(new FakeGuiGame().asGui());
        Thread engine = waitAtAPrompt(opponent);

        action.run();

        engine.join(5000);
        return threads;
    }

    private static AbstractGuiGame guiFor(final HumanControlledGame g) {
        AbstractGuiGame gui = Mockito.mock(AbstractGuiGame.class,
                Mockito.withSettings().useConstructor().defaultAnswer(Mockito.CALLS_REAL_METHODS));
        Mockito.doReturn(true).when(gui).showConfirmDialog(anyString(), anyString(), anyString(), anyString(), anyBoolean());
        gui.setGameView(g.game.getView());
        gui.setOriginalGameController(g.human.getView(), g.controller);
        return gui;
    }

    private static Thread waitAtAPrompt(final PlayerControllerHuman player) {
        InputConfirm prompt = new InputConfirm(player, "", "", "", true);
        player.getInputQueue().setInput(prompt);
        Thread engine = new Thread(prompt::awaitLatchRelease, "Game-prompt");
        engine.setDaemon(true);
        engine.start();
        return engine;
    }

    // The mobile game menu concedes on a game thread
    private static void onGameThread(final Runnable action) throws InterruptedException {
        Thread thread = new Thread(action, "Game-test");
        thread.start();
        thread.join();
    }
}
