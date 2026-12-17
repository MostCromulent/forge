// The dialog that sets up a tournament: its structure, its matches, and what may change between rounds

import { useState } from 'preact/hooks';
import { Backdrop, CloseButton } from '../dialog';
import { StepForm, type Step } from '../stepform';
import type { Actions } from '../actions';
import type { AiMatches, BetweenRounds, MatchShape, Structure, StructureChoice, TourneyChoices } from '../protocol';
import { t, type TextKey } from '../text';

interface TourneyValue {
  structure?: Structure;
  rounds?: number;
  games?: number;
  ai?: AiMatches;
  between?: BetweenRounds;
}

/** Each choice's id, name and the sentence that explains it. The setup dialog and the table's tournament bar offer the same choices. */
export const STRUCTURES: [Structure, TextKey, TextKey][] = [
  ['GAUNTLET', 'lblGauntlet', 'lblWebTourneyGauntletSay'],
  ['SINGLE_ELIMINATION', 'lblWebTourneySingleElimination', 'lblWebTourneyEliminationSay'],
  ['ROUND_ROBIN', 'lblWebTourneyRoundRobin', 'lblWebTourneyRoundRobinSay'],
  ['SWISS', 'lblWebTourneySwiss', 'lblWebTourneySwissSay'],
];
export const AI: [AiMatches, TextKey, TextKey][] = [
  ['SIMULATED', 'lblWebTourneySimulated', 'lblWebTourneySimulatedSay'],
  ['WEIGHTED', 'lblWebTourneyWeighted', 'lblWebTourneyWeightedSay'],
];
export const BETWEEN: [BetweenRounds, TextKey, TextKey][] = [
  ['SIDEBOARD', 'lblWebTourneySideboardOnly', 'lblWebTourneySideboardSay'],
  ['FREE', 'lblWebTourneyFreeChanges', 'lblWebTourneyFreeSay'],
  ['LOCKED', 'lblWebTourneyLocked', 'lblWebTourneyLockedSay'],
];
export const SHAPES: [MatchShape, TextKey, TextKey][] = [
  ['ONE_V_ONE', 'lblWebTourneyOneVOne', 'lblWebTourneyOneVOneSay'],
  ['TWO_V_TWO', 'lblWebTourneyTwoVTwo', 'lblWebTourneyTwoVTwoSay'],
  ['TWO_HEADED_GIANT', 'lblTwoHeadedGiant', 'lblWebTourneyTwoHeadedGiantSay'],
];
const GAMES = [1, 3, 5];

export const structureChoice = (choices: TourneyChoices, s: Structure): StructureChoice => choices.structures.find(c => c.structure === s)!;

export const structureName = (s: Structure): string => t(STRUCTURES.find(([id]) => id === s)![1]);

/** A structure's name with its length: "Swiss · 3 rounds", or "Gauntlet · 7 matches". */
export function structureLabel(s: Structure, rounds: number): string {
  return t(s === 'GAUNTLET' ? 'lblWebTourneyNameMatches' : 'lblWebTourneyNameRounds', structureName(s), rounds);
}

export const gamesLabel = (n: number) => (n === 1 ? t('lblWebLimitedOneGame') : t('lblWebLimitedBestOf', n));

function steps(choices: TourneyChoices): Step<TourneyValue>[] {
  const roundsOf = (v: TourneyValue) => v.rounds ?? structureChoice(choices, v.structure!).rounds;
  return [
    {
      id: 'structure', label: t('lblWebTourneyStructure'), hint: t('lblWebTourneyHintStructure'), fields: ['structure'],
      answer: v => (v.structure ? structureLabel(v.structure, roundsOf(v)) : null),
      render: (_, set) => (
        <div class="tiles">
          {STRUCTURES.map(([id, , say]) => {
            const { rounds, blocked } = structureChoice(choices, id);
            return (
              <button key={id} class="tile-choice ty-structure" disabled={!!blocked} onClick={() => set({ structure: id })}>
                <b>{structureLabel(id, rounds)}</b><span>{blocked ?? t(say)}</span>
              </button>
            );
          })}
        </div>
      ),
    },
    {
      id: 'rounds', label: t('lblWebTourneyRounds'), hint: t('lblWebTourneyHintRounds'), fields: ['rounds'],
      applies: v => v.structure === 'SWISS',
      answer: v => (v.rounds ? t('lblWebTourneyRoundsCount', v.rounds) : null),
      render: (_, set) => (
        <div class="tiles ty-tiles">
          {choices.swissRounds.map(n => (
            <button key={n} class="tile-choice" onClick={() => set({ rounds: n })}><b>{t('lblWebTourneyRoundsCount', n)}</b></button>
          ))}
        </div>
      ),
    },
    {
      id: 'games', label: t('lblWebTourneyEachMatch'), hint: t('lblWebTourneyHintEachMatch'), fields: ['games'],
      answer: v => (v.games ? gamesLabel(v.games) : null),
      render: (_, set) => (
        <div class="tiles ty-tiles">
          {GAMES.map(n => <button key={n} class="tile-choice" onClick={() => set({ games: n })}><b>{gamesLabel(n)}</b></button>)}
        </div>
      ),
    },
    {
      id: 'ai', label: t('lblWebTourneyAiVsAi'), hint: t('lblWebTourneyHintAi'), fields: ['ai'],
      applies: v => v.structure !== 'GAUNTLET',
      answer: v => (v.ai ? t(AI.find(([id]) => id === v.ai)![1]) : null),
      render: (_, set) => (
        <div class="tiles">
          {AI.map(([id, name, say]) => <button key={id} class="tile-choice" onClick={() => set({ ai: id })}><b>{t(name)}</b><span>{t(say)}</span></button>)}
          <p class="hint">{t('lblWebTourneyHumanPlayed')}</p>
        </div>
      ),
    },
    {
      id: 'between', label: t('lblWebTourneyBetween'), hint: t('lblWebTourneyHintBetween'), fields: ['between'],
      answer: v => (v.between ? t(BETWEEN.find(([id]) => id === v.between)![1]) : null),
      render: (_, set) => (
        <div class="tiles">
          {BETWEEN.map(([id, name, say]) => <button key={id} class="tile-choice" onClick={() => set({ between: id })}><b>{t(name)}</b><span>{t(say)}</span></button>)}
        </div>
      ),
    },
  ];
}


/** Sets up a tournament between a saved pool's deck and its opponents. choices are the tournaments the pool's field can play. */
export function TourneySetup({ pool, opponents, choices, close, actions }: {
  pool: string; opponents: number; choices: TourneyChoices; close: () => void; actions: Actions;
}) {
  const [value, setValue] = useState<TourneyValue>({});
  const all = steps(choices);
  const rounds = (v: TourneyValue) => (v.structure ? v.rounds ?? structureChoice(choices, v.structure).rounds : null);
  return (
    <Backdrop dismiss={close}>
      <div class="dialog event-setup tourney-setup" role="dialog" aria-label={t('lblWebTourneySetUpTitle')}>
        <CloseButton onClick={close} />
        <StepForm title={t('lblWebTourneySetUpTitle')} steps={all} value={value} onChange={setValue} action={t('lblWebTourneyStart')}
          ticket={{
            kicker: t('lblWebTourneyYourTournament'),
            title: v => (v.structure ? `${pool} · ${structureName(v.structure)}` : pool),
            rows: v => [
              [t('lblPlayers'), t('lblWebTourneyYouAndAi', opponents)],
              [t('lblWebTourneyRounds'), rounds(v) === null ? null : String(rounds(v))],
              [t('lblWebTourneyEachMatch'), v.games ? gamesLabel(v.games) : null],
              ...(v.structure === 'GAUNTLET' ? [] : [[t('lblWebTourneyAiVsAi'), v.ai ? t(AI.find(([id]) => id === v.ai)![1]) : null] as [string, string | null]]),
              [t('lblWebTourneyBetween'), v.between ? t(BETWEEN.find(([id]) => id === v.between)![1]) : null],
            ],
            note: '',
          }}
          submit={() => {
            actions.tourneyStart({ pool, structure: value.structure!, rounds: value.rounds ?? 0, games: value.games!,
              ai: value.ai ?? 'SIMULATED', between: value.between! });
            close();
          }} />
      </div>
    </Backdrop>
  );
}
