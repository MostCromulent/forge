import { useEffect, useState } from 'preact/hooks';
import { TYPES } from '../deck/catalogue';
import { TradePage, pickOf, type Pick, type TradeWords } from '../campaign/trade';
import { balance } from '../campaign/campaign';
import { packPicture } from '../boosterprint';
import type { Actions } from '../actions';
import type { Model } from '../model';
import type { Product } from '../protocol';
import { formatNumber, t } from '../text';
import { CREDITS, Price } from './credits';

/** The token that marks where a sentence shows the credits coin. */
const COIN = '{CR}';

/** A product's picture. One the server has not downloaded is Forge's own printed wrapper with the product's name, as a draft's opening uses. */
function ProductPic({ product }: { product: Product }) {
  const [src, setSrc] = useState<string | null>(null);
  useEffect(() => {
    let here = true;
    void packPicture({ booster: product.image, title: product.name }).then(picture => { if (here) setSrc(picture); });
    return () => { here = false; };
  }, [product.image, product.name]);
  return <span class="qu-product-pic">{src && <img alt="" src={src} />}</span>;
}

/** The shop's packs, boxes and decks that match the search. Each one is picked whole, the same way as a card. */
function Products({ products, picked, toggle, have, text }: {
  products: Product[]; picked: Map<string, Pick>; toggle: (pick: Pick) => void; have: number; text: string;
}) {
  const words = text.trim().toLowerCase();
  const shown = words ? products.filter(p => p.name.toLowerCase().includes(words)) : products;
  if (!shown.length) return null;
  return (
    <div class="qu-products">
      <span class="qu-products-head">{t('lblWebQuestProducts')}</span>
      {shown.map(p => {
        const dear = !picked.has(p.key) && p.price > have;
        return (
          <button key={p.key} class={dear ? 'qu-product dear' : 'qu-product'} data-pick={p.key} aria-pressed={picked.has(p.key)} aria-disabled={dear}
            onClick={() => { if (!dear) toggle({ key: p.key, name: p.name, value: p.price, count: 1, most: 1 }); }}>
            <ProductPic product={p} />
            <span class="qu-product-kind">{p.kind}</span>
            <b>{p.name}</b>
            <Price n={p.price} />
          </button>
        );
      })}
    </div>
  );
}

export function Shop({ model, actions }: { model: Model; actions: Actions }) {
  const words: Record<string, TradeWords> = {
    shop: {
      label: t('lblCardsForSale'),
      verb: n => t('lblWebQuestBuyN', n),
      title: n => t('lblWebQuestBuyTitle', n),
      // Desktop's shop lists the cards not owned first, then the dearest
      sorts: [['owned', 'lblWebTradeSortNotOwned'], ['price', 'lblPrice'], ['name', 'lblName'], ['mv', 'lblCMC']],
      row: price => `${COIN} ${price}`,
      confirm: (_, total) => t('lblWebQuestBuyConfirm', COIN, total),
      count: n => t('lblWebCatalogueLeft', n),
      short: n => t('lblWebQuestCreditsShort', formatNumber(n)),
    },
    inventory: {
      label: t('lblYourCards'),
      verb: n => t('lblWebQuestSellN', n),
      title: n => t('lblWebQuestSellTitle', n),
      sorts: [['new', 'lblWebTradeSortNew'], ['price', 'lblPrice'], ['name', 'lblName'], ['mv', 'lblCMC']],
      row: price => `${COIN} ${price}`,
      confirm: (_, total) => t('lblWebQuestSellConfirm', COIN, total),
      pays: true,
      count: n => `×${n}`,
    },
  };
  const extras = model.trading?.extras ?? [];
  const extraCopies = extras.reduce((sum, row) => sum + (row.count ?? 1), 0);
  return <TradePage model={model} actions={actions} icon={CREDITS} iconLabel={t('lblCredits')} token={COIN} words={words}
    types={TYPES} blocked="" rarities groupLabel={t('lblWebTradeAllSets')} top={(source, picked, toggle, askAbout, text) => (source === 'shop'
      ? <Products products={model.trading?.products ?? []} picked={picked} toggle={toggle} have={balance(model.campaignBar, CREDITS)} text={text} />
      : (
        <div class="qu-products qu-extras">
          <button disabled={!extras.length} title={t('lblWebQuestExtrasHint')} onClick={() => askAbout(extras.map(row => pickOf(row, row.count ?? 1)))}>
            {extraCopies ? t('lblWebQuestSellAllExtrasN', formatNumber(extraCopies)) : t('lblSellAllExtras')}
          </button>
        </div>
      ))} />;
}
