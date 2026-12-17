// A tournament's page: the round, every match's state, the structure, the standings and the event log

import { useEffect, useLayoutEffect, useRef, useState } from 'preact/hooks';
import { Backdrop, Confirm } from '../dialog';
import { HeadControls, PageHeader, SetupHead } from '../header';
import type { Actions } from '../actions';
import { avatarUrl } from '../avatarsleeves';
import type { Model } from '../model';
import type { Decided, LogLine, Mark, Match, MatchAction, TournamentView } from '../protocol';
import { ICONS, Icon } from '../icons';
import { t, type TextKey } from '../text';
import { easedLocal, redrawUi } from '../ui';
import { gamesLabel, SHAPES, structureLabel, structureName } from './tourneysetup';

const DECIDED: Record<Decided, TextKey> = {
  PLAYED: 'lblWebTourneyPlayed', SIMULATED: 'lblWebTourneyTagSimulated', WEIGHTED: 'lblWebTourneyTagWeighted',
  BYE: 'lblWebTourneyBye', FORFEIT: 'lblWebTourneyForfeit',
};

const nameOf = (view: TournamentView, entrant: number) => view.entrants[entrant]?.name ?? '';
const record = (view: TournamentView, entrant: number) => {
  const s = view.standings.find(x => x.entrant === entrant);
  return s ? `${s.wins + s.byes}–${s.losses}` : '0–0';
};
const hasYou = (m: Match) => m.players.includes(0);
const youTag = (entrant: number) => (entrant === 0 ? <span class="ty-you">{t('lblWebTourneyYouTag')}</span> : null);
const live = (m: Match) => m.state === 'PLAYING' || m.state === 'SIMULATING';
/** An AI match nobody has asked to be played yet. */
const unasked = (m: Match) => !hasYou(m) && (m.state === 'WAITING' || m.state === 'STOPPED');

/** The round's buttons for its AI matches not yet asked for: by the tournament's AI against AI setting, simulate them or skip that. */
function RoundButtons({ view, actions, main }: { view: TournamentView; actions: Actions; main?: boolean }) {
  if (view.settings.ai === 'WEIGHTED') {
    return <button class={main ? 'primary' : undefined} title={t('lblWebTourneySkipSimsSay')} onClick={() => actions.tourneyWeighted()}>{t('lblWebTourneyDecideAi')}</button>;
  }
  return <>
    <button title={t('lblWebTourneySkipSimsSay')} onClick={() => actions.tourneyWeighted()}>{t('lblWebTourneySkipSims')}</button>
    <button class={main ? 'primary' : undefined} onClick={() => actions.tourneySimulateAll()}>{t('lblWebTourneySimulateAll')}</button>
  </>;
}

/** The page of a tournament started or loaded from a table. */
export function TableTourneyPage({ model, actions }: { model: Model; actions: Actions }) {
  const view = model.tourney?.view;
  const trail = [{ label: t('lblStart') }, { label: t('lblConstructed') }, { label: t('lblTournament') }];
  return (
    <div class="limited-page">
      <PageHeader class="limited-head"><div class="head-right"><HeadControls /></div></PageHeader>
      <SetupHead trail={trail} title={view ? t('lblWebTourneyTableTitle', view.name) : t('lblTournament')} />
      {model.error && <ErrorDialog model={model} />}
      {view && <Tourney view={view} actions={actions} saved face={model.tourney?.avatar}
        edit={model.tourney?.deckKey ? () => actions.openEditor({ key: model.tourney!.deckKey! }) : undefined} />}
    </div>
  );
}

/** A refusal from the server, such as a deck change Between rounds does not allow, shown over the tournament until dismissed. */
export function ErrorDialog({ model }: { model: Model }) {
  const close = () => {
    model.error = null;
    redrawUi();
  };
  return (
    <Backdrop cls="ty-error" dismiss={close}>
      <div class="dialog" role="alertdialog" aria-label={model.error!}>
        <p class="hint">{model.error}</p>
        <div class="actions"><button class="primary" onClick={close}>{t('lblOK')}</button></div>
      </div>
    </Backdrop>
  );
}

type Tab = 'matches' | 'schedule' | 'bracket' | 'standings' | 'log';

const TAB_NAMES: Record<Tab, TextKey> = {
  matches: 'lblWebTourneyMatches', schedule: 'lblWebTourneySchedule', bracket: 'lblBracket',
  standings: 'lblWebTourneyStandings', log: 'lblWebTourneyLog',
};

function tabsOf(view: TournamentView): Tab[] {
  switch (view.settings.structure) {
    case 'SINGLE_ELIMINATION': return ['bracket', 'standings', 'log'];
    case 'ROUND_ROBIN': return ['matches', 'schedule', 'standings', 'log'];
    default: return ['matches', 'standings', 'log'];
  }
}

/** A bracket opens on itself, which holds its matches too. Otherwise the page opens on the matches during play, and on the final standings once it is over. */
const openingTab = (view: TournamentView): Tab =>
  view.settings.structure === 'SINGLE_ELIMINATION' ? 'bracket' : view.over ? 'standings' : 'matches';

/** Whether the player had won or was out when each tournament was last drawn, by its key. A match is played off this page, so this outlives it. */
const seen = new Map<string, { won: boolean; out: boolean }>();

/**
 * saved is kept after every match, so it is quit beside its title and can be loaded again. An unsaved one is ended from its tabs.
 * Both ask first. edit opens the player's deck
 * between rounds. face is the player's avatar, shown when they win or are eliminated.
 */
export function Tourney({ view, actions, saved, edit, face }: { view: TournamentView; actions: Actions; saved?: boolean; edit?: () => void; face?: number }) {
  const [ending, setEnding] = useState(false);
  const [quitting, setQuitting] = useState(false);
  const [moment, setMoment] = useState<'won' | 'out' | null>(null);
  const [fresh, setFresh] = useState(false);
  const key = `${view.name}/${view.entrants.map(e => e.name).join('/')}`;
  const won = view.over && view.champion === 0;
  const out = !!view.entrants[0]?.out;
  // A moment only for a change seen on this page: a tournament loaded already won or lost shows none
  useEffect(() => {
    const before = seen.get(key);
    seen.set(key, { won, out });
    if (before && won && !before.won) setMoment('won');
    else if (before && out && !before.out) setMoment('out');
  }, [key, won, out]);
  const lost = lostMatch(view);
  const [tab, setTab] = useState<Tab>(() => openingTab(view));
  useEffect(() => setTab(openingTab(view)), [view.over, view.settings.structure]);
  const gauntlet = view.settings.structure === 'GAUNTLET';
  const teamed = view.settings.shape !== 'ONE_V_ONE';
  const round = view.schedule[view.round - 1] ?? [];
  const mine = round.find(hasYou);
  // A tab change slides the page in the direction of the new tab, as the campaign pages do (dialogs.css)
  const pickTab = (to: Tab) => {
    const order = tabsOf(view);
    if (to !== tab) easedLocal(() => setTab(to), () => ({ way: order.indexOf(to) > order.indexOf(tab) ? 'on' : 'back' }));
  };
  const leave = saved ? null
    : <button class="ty-end" onClick={() => setEnding(true)}><span class="long">{t('lblWebTourneyEnd')}</span><span class="short">{t('lblWebTourneyEndShort')}</span></button>;
  return (
    <div class="tourney">
      <div class="ty-title">
        <div>
          <h2>{structureLabel(view.settings.structure, view.rounds)}</h2>
          <p class="muted">{[gauntlet || view.over ? null : t('lblWebTourneyRoundOf', view.round, view.rounds),
            teamed ? t('lblWebTourneyYouAndAiTeams', view.entrants.length - 1) : t('lblWebTourneyYouAndAi', view.entrants.length - 1),
            teamed ? t(SHAPES.find(([id]) => id === view.settings.shape)![1]) : null, gamesLabel(view.settings.games),
            gauntlet ? null : t(view.settings.ai === 'SIMULATED' ? 'lblWebTourneySimulated' : 'lblWebTourneyWeighted')]
            .filter(Boolean).join(' · ')}</p>
        </div>
        {saved && <button onClick={() => setQuitting(true)}>{t('btnSaveQuit')}</button>}
      </div>
      {out && !view.over && lost && <Eliminated view={view} m={lost} fresh={fresh} />}
      {view.over ? <Finished view={view} fresh={fresh} /> : <YourMatch view={view} mine={mine} actions={actions} edit={view.settings.between === 'LOCKED' ? undefined : edit} />}
      {gauntlet ? (
        <>
          <section class="ty-card" aria-label={structureName(view.settings.structure)}>
            <div class="ty-card-head"><span class="kicker">{structureName(view.settings.structure)}</span>{leave}</div>
            <Run view={view} />
          </section>
          <Log view={view} />
        </>
      ) : (
        <>
          <div class="ty-tabs" role="tablist">
            {tabsOf(view).map(x => (
              <button key={x} role="tab" aria-selected={x === tab} onClick={() => pickTab(x)}>
                {x === 'log' ? <><span class="long">{t('lblWebTourneyLog')}</span><span class="short">{t('lblLog')}</span></> : t(TAB_NAMES[x])}
                {(x === 'matches' || x === 'bracket') && !view.over && <span class="ty-tab-sub">{t('lblWebTourneyDoneOf', round.filter(m => m.state === 'DONE').length, round.length)}</span>}
              </button>
            ))}
            {leave}
          </div>
          <div class="ty-panel">
            {tab === 'matches' && <Matches view={view} actions={actions} />}
            {tab === 'schedule' && <section class="ty-card"><Columns view={view} /></section>}
            {tab === 'bracket' && <><Matches view={view} actions={actions} /><section class="ty-card"><Bracket view={view} id={key} /></section></>}
            {tab === 'standings' && <Standings view={view} />}
            {tab === 'log' && <Log view={view} />}
          </div>
        </>
      )}
      {moment && (
        <Moment face={face} won={moment === 'won'} kicker={moment === 'won' ? t('lblWebTourneyOver') : lost ? t('lblWebTourneyYourMatch', lost.round) : ''}
          title={moment === 'won' ? t('lblWebTourneyChampion', nameOf(view, 0)) : t('lblWebTourneyEliminated')}
          line={moment === 'won' ? structureLabel(view.settings.structure, view.rounds) : lost ? beatLine(view, lost) : ''}
          done={() => { setMoment(null); setFresh(true); }} />
      )}
      {quitting && <Confirm title={t('lblWebTourneyQuitAsk')} text={t('lblWebTourneyQuitSay')} back={() => setQuitting(false)} backLabel={t('lblWebTourneyKeep')}
        go={() => { setQuitting(false); actions.tourneyEnd(); }} goLabel={t('btnSaveQuit')} />}
      {ending && <Confirm title={t('lblWebTourneyEnd')} text={t('lblWebTourneyEndAsk')} back={() => setEnding(false)} backLabel={t('lblWebTourneyKeep')}
        go={() => { setEnding(false); actions.tourneyEnd(); }} goLabel={t('lblWebTourneyEnd')} danger />}
    </div>
  );
}

/** One round's matches. The round row picks the round, and returns to the current round when a new one starts. */
function Matches({ view, actions }: { view: TournamentView; actions: Actions }) {
  const [shown, setShown] = useState(view.round);
  const act = (n: number, action: MatchAction) => actions.tourneyMatch(shown, n, action);
  useEffect(() => setShown(view.round), [view.round]);
  const paired = view.schedule.reduce((last, ms, i) => (ms.length ? i + 1 : last), 1);
  const list = view.schedule[shown - 1] ?? [];
  const doneIn = (ms: Match[]) => ms.filter(m => m.state === 'DONE').length;
  const left = shown === view.round && !view.over ? list.filter(unasked).length : 0;
  const future = shown > view.round;
  return (
    <section class="ty-card" aria-label={t('lblWebTourneyRoundN', shown)}>
      <div class={view.rounds > 5 ? 'ty-rounds compact' : 'ty-rounds'}>
        <div class="ty-round-row" role="group">
          {view.schedule.map((ms, i) => {
            const r = i + 1;
            const state = r < view.round || (view.over && r === view.round) ? 'done' : r === view.round ? 'now' : 'todo';
            return (
              <button key={r} class={state} aria-pressed={r === shown} disabled={r > paired} onClick={() => setShown(r)}>
                <b>{t('lblWebTourneyRoundN', r)}</b>
                <span>{ms.length && r <= view.round ? t('lblWebTourneyDoneOf', doneIn(ms), ms.length) : '\u00a0'}</span>
              </button>
            );
          })}
        </div>
        <div class="ty-round-step">
          <button aria-label={t('lblWebTourneyRoundN', shown - 1)} disabled={shown <= 1} onClick={() => setShown(shown - 1)}>‹</button>
          <b>{t('lblWebTourneyRoundOf', shown, view.rounds)}</b>
          <button aria-label={t('lblWebTourneyRoundN', shown + 1)} disabled={shown >= paired} onClick={() => setShown(shown + 1)}>›</button>
          {!future && <span class="muted">{t('lblWebTourneyDoneOf', doneIn(list), list.length)}</span>}
        </div>
      </div>
      {list.map((m, i) => <MatchRow key={i} n={i + 1} m={m} view={view} future={future} act={action => act(i, action)} />)}
      {left > 0 && (
        <div class="ty-host">
          <span class="muted">{left === 1 ? t('lblWebTourneyAiLeftInOne', shown) : t('lblWebTourneyAiLeftIn', left, shown)}</span>
          <RoundButtons view={view} actions={actions} />
        </div>
      )}
    </section>
  );
}

/** The player's last lost match, which put them out. */
function lostMatch(view: TournamentView): Match | undefined {
  return view.schedule.flat().filter(m => m.state === 'DONE' && hasYou(m) && m.players[m.winner] !== 0).pop();
}

const beatLine = (view: TournamentView, m: Match) => {
  const w = m.winner, l = 1 - m.winner;
  return t('lblWebTourneyBeat', nameOf(view, m.players[w]), nameOf(view, m.players[l]), m.games[w] ?? 0, m.games[l] ?? 0);
};

/** Tells a player who is out of a tournament that is still being played. fresh drops it in, once the moment that announced it closes. */
function Eliminated({ view, m, fresh }: { view: TournamentView; m: Match; fresh: boolean }) {
  return (
    <div class={fresh ? 'ty-card ty-mine ty-out fresh' : 'ty-card ty-mine ty-out'}>
      <div class="ty-mine-who">
        <span class="kicker">{t('lblWebTourneyYourMatch', m.round)}</span>
        <b>{t('lblWebTourneyEliminated')}</b>
        <span class="muted">{beatLine(view, m)}</span>
      </div>
    </div>
  );
}

const MOMENT_MS = { won: 4200, out: 3400 };
/** How long the moment takes to fade out (limited.css). */
const MOMENT_OUT_MS = 480;
const MOTES = 24;

/** The player's portrait over the dimmed page when they win the tournament or are eliminated. It closes by itself, or on a click. */
function Moment({ face, won, kicker, title, line, done }: { face?: number; won: boolean; kicker: string; title: string; line: string; done: () => void }) {
  const [leaving, setLeaving] = useState(false);
  const close = () => setLeaving(true);
  useEffect(() => {
    const timer = window.setTimeout(close, won ? MOMENT_MS.won : MOMENT_MS.out);
    return () => window.clearTimeout(timer);
  }, []);
  useEffect(() => {
    if (!leaving) return;
    const timer = window.setTimeout(done, MOMENT_OUT_MS);
    return () => window.clearTimeout(timer);
  }, [leaving]);
  return (
    <div class={['ty-moment', won ? 'won' : 'out', leaving ? 'leaving' : ''].filter(Boolean).join(' ')} onClick={close}>
      <div class="ty-moment-stage">
        {won && <span class="ty-rays" />}
        <div class="ty-moment-face" style={{ backgroundImage: `url("${avatarUrl(face ?? 0)}")` }} />
        <span class="kicker">{kicker}</span>
        <h1>{title}</h1>
        <p>{line}</p>
        {won && <Motes count={MOTES} spread={200} />}
      </div>
      <span class="ty-moment-skip">{t('lblContinue')}</span>
    </div>
  );
}

/** Sparks that rise from the middle of their parent, each from a random place and after a random wait. */
function Motes({ count, spread }: { count: number; spread: number }) {
  const [motes] = useState(() => Array.from({ length: count }, () =>
    `--x: ${((Math.random() - .5) * spread).toFixed(0)}px; --drift: ${((Math.random() - .5) * 80).toFixed(0)}px; --wait: ${(.3 + Math.random() * 1.2).toFixed(2)}s`));
  return <span class="ty-motes" aria-hidden="true">{motes.map((s, i) => <i key={i} style={s} />)}</span>;
}

function Finished({ view, fresh }: { view: TournamentView; fresh?: boolean }) {
  const gauntlet = view.settings.structure === 'GAUNTLET';
  const played = view.schedule.filter(r => r.some(m => m.state === 'DONE')).length;
  const line = gauntlet
    ? (view.champion === 0 ? t('lblWebTourneyRunWon', view.rounds) : t('lblWebTourneyRunEnded', played, view.rounds))
    : t('lblWebTourneyChampion', nameOf(view, view.champion));
  return (
    <div class={['ty-over', view.champion === 0 ? 'you' : '', fresh && view.champion === 0 ? 'fresh' : ''].filter(Boolean).join(' ')}>
      {view.champion === 0 && (
        <span class="ty-cup">
          <span class="ty-rays" />
          <Icon d={ICONS.trophy} cls="ty-cup-icon" />
          {fresh && <Motes count={14} spread={40} />}
        </span>
      )}
      <span class="kicker">{t('lblWebTourneyOver')}</span>
      <b>{line}</b>
      {fresh && view.champion === 0 && <span class="ty-sweep" />}
    </div>
  );
}

function YourMatch({ view, mine, actions, edit }: { view: TournamentView; mine?: Match; actions: Actions; edit?: () => void }) {
  if (!mine || mine.state === 'DONE') {
    // With the player's match over, what holds the round up is its AI matches
    const round = view.schedule[view.round - 1] ?? [];
    const left = round.filter(m => !hasYou(m) && m.state !== 'DONE').length;
    if (!left) {
      return <div class="ty-card ty-mine none"><span class="muted">{t('lblWebTourneyNoMatch')}</span></div>;
    }
    return (
      <div class="ty-card ty-mine">
        <div class="ty-mine-who">
          <span class="kicker">{t('lblWebTourneyRoundN', view.round)}</span>
          <b>{left === 1 ? t('lblWebTourneyAiLeftOne') : t('lblWebTourneyAiLeft', left)}</b>
          {view.round < view.rounds && <span class="muted">{t('lblWebTourneyPairedAfter', view.round + 1)}</span>}
        </div>
        {round.some(unasked) && <div class="ty-mine-act"><RoundButtons view={view} actions={actions} main /></div>}
      </div>
    );
  }
  const other = mine.players.find(p => p !== 0) ?? 0;
  return (
    <div class="ty-card ty-mine">
      <div class="ty-mine-who">
        <span class="kicker">{t('lblWebTourneyYourMatch', mine.round)}</span>
        <b>{nameOf(view, 0)} <span class="muted">{t('lblWebTourneyVs')}</span> {nameOf(view, other)}</b>
        <span class="muted">{t('lblWebTourneyRecords', record(view, 0), record(view, other), view.settings.games)}</span>
      </div>
      <div class="ty-mine-act">
        {mine.state === 'WAITING' && <>
          {edit && <button onClick={edit}>{t('btnEditDeck')}</button>}
          <button class="primary" onClick={() => actions.tourneyReady()}>{t('lblPlay')}</button>
        </>}
        {mine.state === 'NEXT' && <>
          <Status kind="next" label={t('lblNext')} />
          <span class="muted">{t('lblWebTourneyStartsAfter')}</span>
        </>}
        {live(mine) && <Status kind="running" label={t('lblWebTourneyYourMatchNow')} />}
      </div>
    </div>
  );
}

function Status({ kind, label, detail }: { kind: 'waiting' | 'next' | 'running' | 'done'; label: string; detail?: string }) {
  return (
    <span class={`ty-status ${kind}`}>
      <i aria-hidden="true" />
      <b>{label}</b>
      {detail && <span class="muted">{detail}</span>}
    </span>
  );
}

function Tag({ decided }: { decided: Decided }) {
  return <span class="ty-tag">{t(DECIDED[decided])}</span>;
}

/** future is a round not yet reached, whose matches have no state to show. */
function MatchRow({ n, m, view, future, act }: { n: number; m: Match; view: TournamentView; future?: boolean; act: (a: MatchAction) => void }) {
  const [a, b] = m.players;
  const who = (p: number | undefined) => p === undefined ? null
    : <span class={p === 0 ? 'you' : undefined}>{nameOf(view, p)}{youTag(p)} <span class="rec">{record(view, p)}</span></span>;
  let status;
  if (future) {
    status = null;
  } else if (m.state === 'DONE') {
    status = m.decided === 'BYE'
      ? <Status kind="done" label={t('lblWebTourneyHasBye', nameOf(view, a))} />
      : <><Status kind="done" label={`${nameOf(view, m.players[m.winner])} ${m.games[m.winner]}–${m.games[1 - m.winner]}`} />{m.decided && <Tag decided={m.decided} />}</>;
  } else if (live(m)) {
    status = (
      <div class="ty-live">
        <Status kind="running" label={t(m.state === 'SIMULATING' ? 'lblWebTourneySimulating' : 'lblWebTourneyPlayingNow')}
          detail={m.turn ? t('lblWebTourneyGameProgress', m.game, m.turn, m.games[0] ?? 0, m.games[1] ?? 0)
            : t('lblWebTourneyGameScore', m.game, m.games[0] ?? 0, m.games[1] ?? 0)} />
        <span class="ty-bar"><i style={{ width: `${Math.min(100, ((m.game - 1) / view.settings.games) * 100)}%` }} /></span>
      </div>
    );
  } else if (m.state === 'NEXT') {
    status = <Status kind="next" label={t('lblNext')} />;
  } else if (m.state === 'QUEUED') {
    status = <Status kind="next" label={t('lblWebTourneyQueued')} />;
  } else if (hasYou(m)) {
    status = <Status kind="waiting" label={t('lblWebTourneyWaitingYou')} />;
  } else {
    status = <Status kind="waiting" label={t('lblWebTourneyWaiting')} detail={m.state === 'STOPPED' ? t('lblWebTourneyStoppedForYou') : undefined} />;
  }
  let buttons = null;
  if (!future && unasked(m)) {
    buttons = <>
      <button class="sim" onClick={() => act('SIMULATE')}><Icon d={ICONS.autoPass} />{t('lblWebTourneySimulate')}</button>
      <button class="watch" onClick={() => act('WATCH')}><Icon d={ICONS.eye} />{t('lblWebTourneyWatch')}</button>
    </>;
  } else if (!future && !hasYou(m) && (m.state === 'QUEUED' || m.state === 'SIMULATING')) {
    buttons = <button class="watch" onClick={() => act('STOP')}><Icon d={ICONS.stop} />{t('lblWebTourneyStop')}</button>;
  }
  return (
    <div class={['ty-row', hasYou(m) ? 'mine' : '', m.state === 'DONE' && !hasYou(m) ? 'settled' : ''].filter(Boolean).join(' ')}>
      <span class="n">{n}</span>
      <span class="who">{who(a)}{b !== undefined && <> <span class="muted">{t('lblWebTourneyVs')}</span> {who(b)}</>}</span>
      <span class="st">{status}</span>
      <span class="act">{buttons}</span>
    </div>
  );
}

/** A match as a box of two lines, the winner in bold and the loser dimmed. */
/**
 * just is set when the match has only now finished, as the style that staggers its animation. arrive holds the players who have only now
 * won their way into this match, each with its stagger.
 */
function MatchBox({ m, view, dim, just, arrive }: { m?: Match; view: TournamentView; dim?: boolean; just?: string; arrive?: Map<number, string> }) {
  if (!m) return <div class="ty-box empty" />;
  // The player's gold box ends at the match that put them out
  const yours = hasYou(m) && !(m.state === 'DONE' && m.players[m.winner] !== 0);
  const cls = ['ty-box', yours ? 'you' : '', live(m) ? 'running' : '', dim ? 'future' : '', just ? 'just' : ''].filter(Boolean).join(' ');
  if (m.decided === 'BYE' || m.players.length === 1) {
    return <div class={cls}><div><span>{nameOf(view, m.players[0])}</span><span class="ty-tag">{t('lblWebTourneyBye')}</span></div></div>;
  }
  return (
    <div class={cls} style={just}>
      {m.players.map((p, i) => {
        const state = m.state === 'DONE' ? (m.winner === i ? 'w' : 'l') : '';
        const score = m.state === 'DONE' || live(m) ? String(m.games[i] ?? 0) : m.state === 'NEXT' ? (i === 0 ? t('lblNext') : '') : '';
        const cls = [state, arrive?.has(p) ? 'arrive' : ''].filter(Boolean).join(' ');
        return <div key={p} class={cls || undefined} style={arrive?.get(p) ?? just}><span>{nameOf(view, p)}{youTag(p)}</span><span class="g">{score}</span></div>;
      })}
    </div>
  );
}

/** One column a round. Rounds still to come are dimmed. A Swiss round appears once it is paired. */
function Columns({ view }: { view: TournamentView }) {
  return (
    <div class="ty-columns">
      {view.schedule.map((matches, i) => {
        const r = i + 1;
        const future = !view.over && r > view.round;
        return (
          <div key={r} class={future ? 'ty-col future' : r === view.round && !view.over ? 'ty-col now' : 'ty-col'}>
            <span class="kicker">{t('lblWebTourneyRoundN', r)}</span>
            {matches.length === 0
              ? <div class="ty-unpaired muted">{t('lblWebTourneyNotPaired', r - 1)}</div>
              : matches.map((m, k) => <MatchBox key={k} m={m} view={view} dim={future} />)}
          </div>
        );
      })}
    </div>
  );
}

/** The bracket tree. Each round's column holds half the boxes of the one before, centred between the two that feed it. */
/** When each finished match of a bracket was first drawn, by tournament. A result drawn within FRESH_MS moves along the bracket. */
const resultsSeen = new Map<string, Map<string, number>>();
const FRESH_MS = 2600;

/** The bracket's matches finished since it was last drawn, as round/slot. A bracket drawn for the first time, as when loaded, has none. */
function freshResults(id: string, view: TournamentView): string[] {
  const now = Date.now();
  const known = resultsSeen.has(id);
  const seen = resultsSeen.get(id) ?? new Map<string, number>();
  resultsSeen.set(id, seen);
  const fresh: string[] = [];
  view.schedule.forEach((ms, r) => ms.forEach((m, k) => {
    if (m.state !== 'DONE') return;
    const at = `${r}/${k}`;
    if (!seen.has(at)) seen.set(at, known ? now : 0);
    if (now - seen.get(at)! < FRESH_MS) fresh.push(at);
  }));
  return fresh;
}

const winnerOf = (m?: Match) => (m?.state === 'DONE' ? m.players[m.winner] : undefined);

/** A line from a match to the one its winner plays next. just is set while its result is new, as the style that staggers it. */
type Link = { d: string; you: boolean; just?: string };

function Bracket({ view, id }: { view: TournamentView; id: string }) {
  const first = view.schedule[0]?.length ?? 0;
  const fresh = freshResults(id, view);
  // Results that land together move one after another
  const stagger = (at: string) => (fresh.includes(at) ? `--d: ${(fresh.indexOf(at) * .15).toFixed(2)}s` : undefined);
  const final = view.schedule.length ? `${view.schedule.length - 1}/0` : '';
  const champion = view.over && view.champion >= 0 ? nameOf(view, view.champion) : null;
  /** A slot of round i: its match, or before that is paired, the winners known so far of the two matches that feed it. */
  const slot = (i: number, k: number) => {
    const feeders = i ? [view.schedule[i - 1][2 * k], view.schedule[i - 1][2 * k + 1]] : [];
    const arrive = new Map<number, string>();
    feeders.forEach((f, j) => {
      const w = winnerOf(f), at = `${i - 1}/${2 * k + j}`;
      if (w !== undefined && fresh.includes(at)) arrive.set(w, stagger(at)!);
    });
    const m = view.schedule[i][k];
    const ahead = feeders.map(winnerOf);
    if (!m && ahead.some(w => w !== undefined)) {
      return (
        <div class="ty-box future">
          {ahead.map((w, j) => <div key={j} class={w !== undefined && arrive.has(w) ? 'arrive' : undefined} style={w === undefined ? undefined : arrive.get(w)}>
            <span>{w === undefined ? '\u00a0' : <>{nameOf(view, w)}{youTag(w)}</>}</span></div>)}
        </div>
      );
    }
    return <MatchBox m={m} view={view} just={stagger(`${i}/${k}`)} arrive={arrive} />;
  };
  const ref = useRef<HTMLDivElement>(null);
  const [links, setLinks] = useState<Link[]>([]);
  // Joins each match to the one its winner plays next: slot k of a round feeds slot k/2 of the next. The player's own path is gold
  useLayoutEffect(() => {
    const el = ref.current;
    if (!el) return;
    const draw = () => {
      const o = el.getBoundingClientRect();
      const x = (v: number) => v - o.left + el.scrollLeft;
      const y = (r: DOMRect) => r.top + r.height / 2 - o.top;
      const cols = [...el.querySelectorAll('.ty-bcol')].map(c => [...c.querySelectorAll('.ty-box, .ty-champ')]);
      const paths: Link[] = [];
      cols.forEach((col, i) => col.forEach((from, k) => {
        const to = cols[i + 1]?.[k >> 1];
        if (!to) return;
        const a = from.getBoundingClientRect(), z = to.getBoundingClientRect();
        const mid = (x(a.right) + x(z.left)) / 2;
        paths.push({ d: `M${x(a.right)},${y(a)} H${mid} V${y(z)} H${x(z.left)}`, you: from.classList.contains('you') && to.classList.contains('you'),
          just: from.classList.contains('just') ? from.getAttribute('style') ?? '' : undefined });
      }));
      setLinks(paths);
    };
    draw();
    const watch = new ResizeObserver(draw);
    watch.observe(el);
    return () => watch.disconnect();
  }, [view]);
  return (
    <div class="ty-bracket" ref={ref}>
      <svg class="ty-links" aria-hidden="true">
        {links.map((p, i) => <path key={i} d={p.d} pathLength={1} class={[p.you ? 'you' : '', p.just === undefined ? '' : 'just'].filter(Boolean).join(' ') || undefined} style={p.just} />)}
      </svg>
      {view.schedule.map((matches, i) => {
        const slots = Math.max(1, first >> i);
        return (
          <div key={i} class="ty-bcol">
            <span class="kicker">{roundName(i + 1, view.rounds)}</span>
            <div class="ty-bslots">
              {Array.from({ length: slots }, (_, k) => <div key={k} class="ty-bslot">{slot(i, k)}</div>)}
            </div>
          </div>
        );
      })}
      <div class="ty-bcol">
        <span class="kicker">{t('lblWebTourneyChampionCol')}</span>
        <div class="ty-bslots"><div class="ty-bslot"><div class={['ty-champ', champion ? 'won' : '', champion && view.champion === 0 ? 'you' : '', champion && fresh.includes(final) ? 'arrive' : ''].filter(Boolean).join(' ')}
                style={stagger(final)}><span>{champion}</span></div></div></div>
      </div>
    </div>
  );
}

function roundName(r: number, rounds: number): string {
  const fromEnd = rounds - r;
  if (fromEnd === 0) return t('lblFinalMatch');
  if (fromEnd === 1) return t('lblSemifinals');
  if (fromEnd === 2) return t('lblQuarterfinals');
  return t('lblWebTourneyRoundN', r);
}

/** The gauntlet as a chain of opponents: beaten, playing, and still to come. */
function Run({ view }: { view: TournamentView }) {
  return (
    <ol class="ty-run">
      {view.entrants.slice(1).map((e, i) => {
        const m = view.schedule[i]?.[0];
        const state = !m ? 'todo' : m.state === 'DONE' ? (m.players[m.winner] === 0 ? 'won' : 'lost') : live(m) ? 'running' : 'next';
        const mineAt = m ? m.players.indexOf(0) : 0;
        const line = !m ? '' : m.state === 'DONE' ? `${m.games[mineAt] ?? 0}–${m.games[1 - mineAt] ?? 0}` : live(m) ? t('lblWebTourneyGameScore', m.game, m.games[0] ?? 0, m.games[1] ?? 0) : t('lblNext');
        return (
          <li key={i} class={state}>
            <i aria-hidden="true" />
            <b>{e.name}</b>
            <span>{line}</span>
          </li>
        );
      })}
    </ol>
  );
}

function Standings({ view }: { view: TournamentView }) {
  const strips = view.settings.structure === 'ROUND_ROBIN' || view.settings.structure === 'SWISS';
  return (
    <section class="ty-card ty-standings" aria-label={t('lblWebTourneyStandings')}>
      <table>
        <thead>
          <tr><th>#</th><th>{t(view.settings.shape === 'ONE_V_ONE' ? 'lblPlayer' : 'lblTeam')}</th><th>{t('lblWebTourneyWinLoss')}</th><th>{t('lblWebTourneyPoints')}</th>
            <th class="tb">{t('lblWebTourneyOmw')}</th><th class="tb">{t('lblWebTourneyGw')}</th></tr>
        </thead>
        <tbody>
          {view.standings.map((s, i) => (
            <tr key={s.entrant} class={s.entrant === 0 ? 'you' : view.entrants[s.entrant]?.out ? 'out' : undefined}>
              <td>{i + 1}</td>
              <td>{nameOf(view, s.entrant)}{youTag(s.entrant)}
                {strips && <span class="ty-strip" aria-label={t('lblWebTourneyByRound')}>
                  {s.strip.map((c, k) => <i key={k} class={MARKS[c][0]} title={stripTitle(view, s.entrant, k + 1)}>{MARKS[c][1]}</i>)}
                </span>}
                <span class="ty-tb muted">{t('lblWebTourneyOmw')} {s.omw}% · {t('lblWebTourneyGw')} {s.gw}%</span>
              </td>
              <td>{s.wins + s.byes}–{s.losses}</td><td>{s.points}</td><td class="tb">{s.omw}%</td><td class="tb">{s.gw}%</td>
            </tr>
          ))}
        </tbody>
      </table>
    </section>
  );
}

/** Each standings mark's class and letter. */
const MARKS: Record<Mark, [string, string]> = { NONE: ['f', ''], WON: ['w', 'W'], LOST: ['l', 'L'], BYE: ['b', 'B'], PLAYING: ['p', ''] };

/** The opponent an entrant met, or meets, in a round. */
function stripTitle(view: TournamentView, entrant: number, round: number): string {
  const m = view.schedule[round - 1]?.find(x => x.players.includes(entrant));
  if (!m) return t('lblWebTourneyRoundN', round);
  const other = m.players.find(p => p !== entrant);
  return other === undefined ? `${t('lblWebTourneyRoundN', round)} · ${t('lblWebTourneyBye')}`
    : `${t('lblWebTourneyRoundN', round)} · ${t('lblWebTourneyVs')} ${nameOf(view, other)}`;
}

function Log({ view }: { view: TournamentView }) {
  const lines = [...view.log].reverse();
  return (
    <section class="ty-card ty-log" aria-label={t('lblWebTourneyLog')}>
      <div class="ty-card-head"><span class="kicker">{t('lblWebTourneyLog')}</span></div>
      <ol>
        {lines.map((l, i) => <li key={view.log.length - i} class={l.players.includes(0) ? 'you' : undefined}>{logText(view, l)}{l.decided && l.decided !== 'PLAYED' && <Tag decided={l.decided} />}</li>)}
      </ol>
    </section>
  );
}

function logText(view: TournamentView, l: LogLine): string {
  if (l.kind === 'PAIRED') return t('lblWebTourneyPaired', l.round);
  if (l.decided === 'BYE') return t('lblWebTourneyHasBye', nameOf(view, l.players[0]));
  const loser = 1 - l.winner;
  return t('lblWebTourneyBeat', nameOf(view, l.players[l.winner]), nameOf(view, l.players[loser]), l.games[l.winner], l.games[loser]);
}
