// The bar above the seats. It shows what is played and by how many players, as labelled fields that each open their own control

import type { ComponentChildren } from 'preact';
import { useEffect, useState } from 'preact/hooks';
import { BackButton, HeadControls, PageHeader, type SetupStep } from '../header';
import { isPortrait } from '../form';
import { ICONS, Icon } from '../icons';
import { t } from '../text';
import type { Actions } from '../actions';
import type { Model } from '../model';
import { Dropdown } from '../dialog';
import { FormatMenu, gameOf, groupsOf, isCardPool } from '../formatmenu';
import { changeUi, ui, type TableTourney } from '../ui';
import { AI, BETWEEN, SHAPES, shapeProblem, STRUCTURES, structureName, structureProblem, swissRounds, teamSize, tourneyRounds } from '../limited/tourneysetup';
import { NameForm } from '../shelf';
import { shortDay, type TextKey } from '../text';
import type { Address, EventFormat, Format, LobbyTable, MatchShape, TourneyRules, TourneySave } from '../protocol';

/** name is the button's accessible name, for a label with no words. cls replaces the button's classes. */
function Popup({ label, name, cls, disabled, children, wide, onOpen }: {
  label: ComponentChildren; name?: string; cls?: string; disabled?: boolean; children: (close: () => void) => ComponentChildren; wide?: boolean; onOpen?: () => void;
}) {
  return (
    <Dropdown cls="popup-anchor" button={(open, toggle) => (
      <button class={cls ?? 'field-value menu-button'} title={name} aria-label={name} aria-expanded={open} disabled={disabled} onClick={() => {
        if (!open) onOpen?.();
        toggle();
      }}>{label}</button>
    )}>{close => <div class={wide ? 'popup wide' : 'popup'} role="dialog">{children(close)}</div>}</Dropdown>
  );
}

/** off dims a field the table's tournament does not use, with note saying so. */
function Field({ name, grow, off, note, children }: { name: string; grow?: boolean; off?: boolean; note?: string; children: ComponentChildren }) {
  return (
    <div class={['field', grow && 'grow', off && 'off'].filter(Boolean).join(' ')} title={note}>
      <span class="field-name">{name}</span>
      {children}
    </div>
  );
}

/** Draft and Sealed in the same shape the server uses for a format, so the menu's card shows them the same way. */
function limitedFormats(): (Format & { kind: EventFormat })[] {
  return [
    { id: 'Draft', kind: 'BOOSTER_DRAFT', name: t('lblDraft'), heading: t('lblLimited'), commander: false, desc: t('lblWebMatchBarDescDraft'),
      facts: [t('lblWebMatchBarFactPicks'), t('lblLifeHas', 20)], play: t('lblWebMatchBarPlayDraft'), deckCards: 40, deckAtLeast: false },
    { id: 'Sealed', kind: 'SEALED', name: t('lblSealed'), heading: t('lblLimited'), commander: false, desc: t('lblWebMatchBarDescSealed'),
      facts: [t('lblWebMatchBarFactPool'), t('lblLifeHas', 20)], play: t('lblWebMatchBarPlaySealed'), deckCards: 40, deckAtLeast: false },
  ];
}

/** The table's Format menu. Only a table offers Draft and Sealed, and only the host may change it. */
export function GameMenu({ lobby, formats, actions }: { lobby: LobbyTable; formats: Format[]; actions: Actions }) {
  const lim = lobby.limited;
  const LIMITED = limitedFormats();
  const pool = lobby.format === 'Constructed' ? lobby.cardPool : null;
  const chosen: Format | undefined = lim ? LIMITED.find(l => l.kind === lim.kind)
    : formats.find(f => (pool ? isCardPool(f) && f.id === pool : !isCardPool(f) && f.id === lobby.format));
  // A new kind of event must wait until the started one is over. Other formats must wait until the draft ends
  const drafting = lim?.phase === 'DRAFTING' && !lim.activeEventId;
  const limitedOffered = lobby.shareable || !!lim;
  const pick = (f: Format) => {
    const kind = LIMITED.find(l => l.id === f.id)?.kind;
    if (kind) {
      actions.setLimited(kind);
    } else {
      if (lim) actions.setLimited(null);
      if (isCardPool(f)) {
        if (lobby.format !== 'Constructed') actions.setFormat('Constructed');
        actions.setCardPool(f.id);
      } else {
        actions.setFormat(gameOf(f));
        if (f.id === 'Constructed' && pool) actions.setCardPool(null);
      }
    }
  };
  const blocked = (f: Format) => (LIMITED.some(l => l.id === f.id) ? !!lim?.started : drafting);
  const groups: [string, Format[]][] = [...groupsOf(formats), ...(limitedOffered ? [[t('lblLimited'), LIMITED] as [string, Format[]]] : [])];
  return (
    <Popup label={chosen?.name ?? lobby.format} disabled={!lobby.host} wide>
      {close => <FormatMenu groups={groups} chosen={chosen} blocked={blocked} explain pick={f => { pick(f); close(); }} />}
    </Popup>
  );
}

/** Why a casual variant cannot be switched on, or null. Momir Basic and MoJhoSto bring their own avatars. */
function variantBlocked(lobby: LobbyTable, formats: Format[], id: string): string | null {
  const format = formats.find(f => f.id === lobby.format);
  return id === 'Vanguard' && format && format.deckCards == null ? t('lblWebMatchBarVanguardOff') : null;
}

function VariantsMenu({ lobby, formats, actions, off }: { lobby: LobbyTable; formats: Format[]; actions: Actions; off?: boolean }) {
  const on = lobby.casualVariants.filter(v => lobby.variantsOn.includes(gameOf(v)));
  return (
    <Popup label={on.length ? on.map(v => v.name).join(', ') : <span class="muted">{t('lblNone')}</span>} disabled={!lobby.host || off}>
      {() => (
        <div class="menu-list kind-menu variant-menu" role="menu" aria-label={t('lblVariants')}>
          {lobby.casualVariants.map(v => {
            const blocked = variantBlocked(lobby, formats, v.id);
            const checked = lobby.variantsOn.includes(gameOf(v));
            return (
              <button key={v.id} role="menuitemcheckbox" aria-checked={checked} disabled={!!blocked} onClick={() => actions.setVariant(gameOf(v), !checked)}>
                {checked ? <Icon d={ICONS.check} /> : <span />}<span>{v.name}</span>
                <small>{blocked ?? v.desc}</small>
              </button>
            );
          })}
        </div>
      )}
    </Popup>
  );
}

/** The seats a lower count removes, in the server's order: open seats, then computers, from the end. A person's seat is never removed. */
export function seatsLeaving(lobby: LobbyTable, count: number): Set<number> {
  const out = new Set<number>();
  let extra = lobby.seats.length - count;
  for (const type of ['OPEN', 'AI']) {
    for (let i = lobby.seats.length - 1; i >= 0 && extra > 0; i--) {
      if (!lobby.seats[i].mine && lobby.seats[i].type === type && !out.has(i)) {
        out.add(i);
        extra--;
      }
    }
  }
  return out;
}

function fewestSeats(lobby: LobbyTable): number {
  return Math.max(2, lobby.seats.filter(s => s.mine || s.type === 'LOCAL' || s.type === 'REMOTE').length);
}

export function PlayerCount({ lobby, actions, preview }: { lobby: LobbyTable; actions: Actions; preview: (count: number | null) => void }) {
  const fewest = fewestSeats(lobby);
  const counts = Array.from({ length: lobby.maxSeats - 1 }, (_, i) => i + 2);
  const drafting = lobby.limited?.phase === 'DRAFTING' && !lobby.limited.activeEventId;
  return (
    <span class="count" role="group" aria-label={t('lblPlayers')} onPointerLeave={() => preview(null)}>
      {counts.map(n => (
        <button key={n} aria-pressed={n === lobby.seats.length} disabled={!lobby.host || drafting || n < fewest || (lobby.fixedPairs && n !== lobby.seats.length)}
          title={n < fewest ? t('lblWebMatchBarFewerSeats') : ''}
          onPointerEnter={() => preview(n < lobby.seats.length ? n : null)}
          onClick={() => { preview(null); actions.setPlayerCount(n); }}>{n}</button>
      ))}
    </span>
  );
}

/** The highest Commander bracket the table plays at, stored in the host's own preferences. 5 means any. Only the host may change it. */
function MaxBracket({ lobby, actions }: { lobby: LobbyTable; actions: Actions }) {
  return (
    <span class="count" role="group" aria-label={t('lblBracket')}>
      {[1, 2, 3, 4, 5].map(n => (
        <button key={n} aria-pressed={n === lobby.maxBracket} disabled={!lobby.host} title={n < 5 ? t('lblWebMatchBarBracketTip', n) : ''}
          onClick={() => actions.setMaxBracket(n)}>{n < 5 ? n : t('lblAny')}</button>
      ))}
    </span>
  );
}

/** Free-for-all, or the seats split into teams. A guest can only read it. Only the host has choices to pick from. */
function Teams({ lobby, actions, off }: { lobby: LobbyTable; actions: Actions; off?: boolean }) {
  const name = (n: number) => (n ? t('lblWebMatchBarNTeams', n) : t('lblWebMatchBarFreeForAll'));
  return (
    <Popup label={name(lobby.teams)} disabled={!lobby.teamChoices.length || off}>
      {close => (
        <div class="menu-list" role="menu">
          {[0, ...lobby.teamChoices].map(n => (
            <button key={n} role="menuitemradio" aria-checked={n === lobby.teams} onClick={() => { close(); actions.setTeams(n); }}>{name(n)}</button>
          ))}
        </div>
      )}
    </Popup>
  );
}

const MATCH_LENGTHS = [1, 3, 5] as const;

/** Best-of-one, three or five, stored in the host's own preferences. Only the host may change it. */
function MatchLength({ lobby, actions }: { lobby: LobbyTable; actions: Actions }) {
  return (
    <span class="count" role="group" aria-label={t('lblWebMatchBarBestOf')}>
      {MATCH_LENGTHS.map(n => (
        <button key={n} aria-pressed={n === lobby.gamesPerMatch} disabled={!lobby.host} title={t('lblWebLimitedBestOf', n)}
          onClick={() => actions.setMatchLength(n)}>{n}</button>
      ))}
    </span>
  );
}

const NEW_TOURNEY: TableTourney = { structure: 'GAUNTLET', rounds: 0, ai: 'SIMULATED', between: 'SIDEBOARD', shape: 'ONE_V_ONE' };

/**
 * A match, or a tournament between the table's seats. Only a table the host plays alone offers a tournament. A tournament
 * plays its format without variants, so picking one switches the table's variants off.
 */
function PlayMode({ lobby, actions }: { lobby: LobbyTable; actions: Actions }) {
  const on = !!ui.tableTourney;
  const pickTourney = () => {
    if (on) return;
    lobby.casualVariants.filter(v => lobby.variantsOn.includes(gameOf(v))).forEach(v => actions.setVariant(gameOf(v), false));
    changeUi(u => { u.tableTourney = { ...NEW_TOURNEY }; });
  };
  return (
    <span class="count" role="group" aria-label={t('lblPlay')}>
      <button aria-pressed={!on} onClick={() => changeUi(u => { u.tableTourney = null; })}>{t('lblMatch')}</button>
      <button aria-pressed={on} disabled={!lobby.host} onClick={pickTourney}>
        {t('lblTournament')}</button>
    </span>
  );
}

/**
 * A menu of named choices, each with its sentence under it, as the Variants menu lists variants. blocked gives the reason a
 * choice cannot be picked, shown in place of its sentence.
 */
function ChoiceMenu<T extends string>({ label, choices, value, pick, blocked }: {
  label: string; choices: [T, TextKey, TextKey][]; value: T; pick: (v: T) => void; blocked?: (v: T) => string | null;
}) {
  return (
    <Popup label={t(choices.find(([id]) => id === value)![1])}>
      {close => (
        <div class="menu-list kind-menu variant-menu" role="menu" aria-label={label}>
          {choices.map(([id, name, say]) => {
            const why = blocked?.(id) ?? null;
            return (
              <button key={id} role="menuitemradio" aria-checked={id === value} disabled={!!why} onClick={() => { pick(id); close(); }}>
                {id === value ? <Icon d={ICONS.check} /> : <span />}<span>{t(name)}</span>
                <small>{why ?? t(say)}</small>
              </button>
            );
          })}
        </div>
      )}
    </Popup>
  );
}

/** The tournament the table starts in place of a match: its own settings, under the table's, and the saved ones it can load instead. */
function TourneyBar({ lobby, tourney, saves, rules, actions }: {
  lobby: LobbyTable; tourney: TableTourney; saves: TourneySave[]; rules: TourneyRules; actions: Actions;
}) {
  const seats = lobby.seats.length;
  const size = teamSize(rules, tourney.shape);
  // A field of teams counts each team once
  const entrants = Math.floor(seats / size);
  const set = (change: Partial<TableTourney>) => changeUi(u => { u.tableTourney = { ...tourney, ...change }; });
  const rounds = tourneyRounds(rules, tourney, entrants);
  // A team shape deals the seats into teams, which each seat's team tab can then change. Seats added later make more teams
  const dealTeams = (shape: MatchShape) => {
    const per = teamSize(rules, shape);
    const teams = per > 1 && seats % per === 0 ? seats / per : 0;
    if (teams !== lobby.teams) actions.setTeams(teams);
  };
  useEffect(() => { if (size > 1) dealTeams(tourney.shape); }, [seats]);
  const pickShape = (shape: MatchShape) => {
    set({ shape, rounds: 0 });
    dealTeams(shape);
  };
  return (
    <div class="ty-table-bar">
      <h3 class="ty-table-head"><Icon d={ICONS.trophy} cls="ty-trophy" />{t('lblTournament')}
        {saves.length > 0 && <span class="ty-load"><LoadMenu saves={saves} actions={actions} /></span>}</h3>
      <div class="match-bar"><div class="fields">
        <Field name={t('lblWebTourneyStructure')}>
          <ChoiceMenu label={t('lblWebTourneyStructure')} choices={STRUCTURES} value={tourney.structure} pick={s => set({ structure: s, rounds: 0 })}
            blocked={s => structureProblem(rules, s, entrants, size > 1)} />
        </Field>
        <Field name={t('lblWebTourneyEachMatch')}>
          <ChoiceMenu label={t('lblWebTourneyEachMatch')} choices={SHAPES} value={tourney.shape} pick={pickShape}
            blocked={s => shapeProblem(rules, s, seats)} />
        </Field>
        <Field name={t('lblWebTourneyRounds')}>
          {tourney.structure === 'SWISS'
            ? (
              <span class="count" role="group" aria-label={t('lblWebTourneyRounds')}>
                {swissRounds(entrants).map(n => <button key={n} aria-pressed={n === rounds} onClick={() => set({ rounds: n })}>{n}</button>)}
              </span>
            )
            : <span class="field-value">{rounds}</span>}
        </Field>
        {tourney.structure !== 'GAUNTLET' && (
          <Field name={t('lblWebTourneyAiVsAi')}><ChoiceMenu label={t('lblWebTourneyAiVsAi')} choices={AI} value={tourney.ai} pick={ai => set({ ai })} /></Field>
        )}
        <Field name={t('lblWebTourneyBetween')} grow>
          <ChoiceMenu label={t('lblWebTourneyBetween')} choices={BETWEEN} value={tourney.between} pick={between => set({ between })} />
        </Field>
      </div></div>
    </div>
  );
}

/** The saved table tournaments. Open leaves the table for the tournament's page. */
function LoadMenu({ saves, actions }: { saves: TourneySave[]; actions: Actions }) {
  const [renaming, setRenaming] = useState<string | null>(null);
  const [deleting, setDeleting] = useState<string | null>(null);
  const [more, setMore] = useState<string | null>(null);
  return (
    <Popup label={<><Icon d={ICONS.folder} />{t('lblWebTourneyLoad')}</>} cls="ty-load-button" wide>
      {close => (
        <div class="ty-saves" role="menu" aria-label={t('lblWebTourneyLoad')}>
          {saves.map(s => (
            <div key={s.id} class="ty-save">
              {renaming === s.id
                ? <NameForm cls="shelf-rename" initial={s.name} label={t('lblRename')} submit={t('lblRename')} cancel={() => setRenaming(null)}
                    done={to => { setRenaming(null); actions.tourneyRename(s.id, to); }} />
                : (
                  <div class="ty-save-text">
                    <b>{s.name}</b>
                    <span class={s.over ? '' : 'ty-underway'}>{s.over ? t('lblWebTourneyFinishedLine', structureName(s.structure))
                      : t('lblWebTourneyUnderway', structureName(s.structure), s.round, s.rounds)}</span>
                    <small>{[s.over ? t('lblWebTourneyYourPlace', s.place) : t('lblWebTourneyYouScore', s.wins, s.losses),
                      t('lblWebLimitedSaved', shortDay(s.saved))].join(' · ')}</small>
                  </div>
                )}
              {deleting === s.id
                ? <>
                    <span class="ev-ask">{t('lblWebTourneyDeleteAsk')}</span>
                    <button onClick={() => setDeleting(null)}>{t('lblKeep')}</button>
                    <button class="danger" onClick={() => { setDeleting(null); actions.tourneyDelete(s.id); }}>{t('lblDelete')}</button>
                  </>
                : renaming !== s.id && <>
                    <button class={s.over ? '' : 'primary'} onClick={() => { close(); actions.tourneyLoad(s.id); }}>{t('lblOpen')}</button>
                    <span class="ev-more">
                      <button class="more" title={t('lblMore')} aria-expanded={more === s.id} onClick={() => setMore(more === s.id ? null : s.id)}>⋯</button>
                      {more === s.id && (
                        <div class="ev-menu" role="menu">
                          <button role="menuitem" class="plain" onClick={() => { setMore(null); setRenaming(s.id); }}>{t('lblRename')}</button>
                          <button role="menuitem" onClick={() => { setMore(null); setDeleting(s.id); }}>{t('lblWebTourneyDelete')}</button>
                        </div>
                      )}
                    </span>
                  </>}
            </div>
          ))}
        </div>
      )}
    </Popup>
  );
}

/** The field names follow the tournament rules. A format says which cards are allowed. A match is the games played between decks. */
export function MatchBar({ lobby, formats, actions, preview, saves, rules }: {
  lobby: LobbyTable; formats: Format[]; actions: Actions; preview: (count: number | null) => void; saves: TourneySave[]; rules: TourneyRules | null;
}) {
  const solo = lobby.host && !lobby.shareable && !!rules;
  const tourney = solo ? ui.tableTourney : null;
  const on = !!tourney;
  useEffect(() => { if (on) actions.tourneySaves(); }, [on]);
  const unused = on ? t('lblWebTourneyNotUsed') : undefined;
  return (
    <>
      <div class="match-bar">
        <div class="fields">
          {solo && <Field name={t('lblPlay')}><PlayMode lobby={lobby} actions={actions} /></Field>}
          <Field name={t('lblFormat')}><GameMenu lobby={lobby} formats={formats} actions={actions} /></Field>
          <Field name={t('lblPlayers')}><PlayerCount lobby={lobby} actions={actions} preview={preview} /></Field>
          {lobby.format === 'Commander' && <Field name={t('lblBracket')}><MaxBracket lobby={lobby} actions={actions} /></Field>}
          <Field name={t('lblWebMatchBarBestOf')}><MatchLength lobby={lobby} actions={actions} /></Field>
          {(lobby.teamChoices.length > 0 || lobby.teams > 0) && (
            <Field name={t('lblWebMatchBarTeams')} off={on} note={unused}><Teams lobby={lobby} actions={actions} off={on} /></Field>
          )}
          <Field name={t('lblVariants')} grow off={on} note={unused}><VariantsMenu lobby={lobby} formats={formats} actions={actions} off={on} /></Field>
        </div>
      </div>
      {tourney && rules && <TourneyBar lobby={lobby} tourney={tourney} saves={saves.filter(s => !s.pool)} rules={rules} actions={actions} />}
    </>
  );
}

/** The button that shows the addresses others join the table at. On a phone it is an icon in the header. */
export function Invite({ model }: { model: Model }) {
  const phone = isPortrait();
  return (
    <Popup label={phone ? <Icon d={ICONS.link} /> : <><Icon d={ICONS.link} />{t('lblWebMatchBarInvite')}</>} name={phone ? t('lblWebMatchBarInvite') : undefined}
      cls={phone ? 'field-value menu-button invite-button' : 'outline invite-button'}>
      {() => (
        <div class="invite">
          <b>{t('lblWebMatchBarOthersJoinAt')}</b>
          <Addresses list={model.addresses ?? []} />
        </div>
      )}
    </Popup>
  );
}

/** How others join, the sound and the options. The dock shows who is here. */
export function TableHeader({ model, lobby, trail }: { model: Model; lobby: LobbyTable; trail: SetupStep[] }) {
  const invite = lobby.shareable ? <Invite model={model} /> : undefined;
  return (
    <PageHeader brand action={invite}>
      <div class="head-right">
        {invite}
        <HeadControls />
        <BackButton trail={trail} />
      </div>
    </PageHeader>
  );
}

function Addresses({ list }: { list: Address[] }) {
  const [copied, setCopied] = useState<string | null>(null);
  if (!list.length) {
    return <p class="muted">{t('lblWebMatchBarWorkingOutAddress')}</p>;
  }
  return <>{list.map(a => (
    <button key={a.url} class="share-row" onClick={() => navigator.clipboard?.writeText(a.url).then(() => setCopied(a.url), () => {})}>
      <span class="share-label">{a.label}</span><code class="share-url">{a.url}</code>
      <span class="share-copy">{t(copied === a.url ? 'lblWebMatchBarCopied' : 'lblCopy')}</span>
    </button>
  ))}</>;
}
