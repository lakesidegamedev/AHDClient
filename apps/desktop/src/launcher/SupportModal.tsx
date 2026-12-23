import "./support-modal.css";

interface TierPlan {
  id: string;
  name: string;
  price: string;
  tagline: string;
  highlighted?: boolean;
  perks: string[];
}

const PLANS: TierPlan[] = [
  {
    id: "supporter",
    name: "Supporter",
    price: "$4.99 / month",
    tagline: "Keep the servers running and unlock core supporter perks.",
    perks: [
      "Ad-free browsing (or player-ads-only option)",
      "1 free player banner ad every 72 hours",
      "Supporter badge in-game and on Discord",
      "Animated GIF profile picture upload",
      "Profile highlight color and static profile borders",
      "Access to supporter chat on Discord",
      "Name on the Supporter Wall",
      "Higher daily Ask Keir energy",
    ],
  },
  {
    id: "supporter-plus",
    name: "Supporter+",
    price: "$9.99 / month",
    tagline: "Full cosmetic set, permanent achievement, and extra reach.",
    highlighted: true,
    perks: [
      "Everything in Supporter",
      "2 free player banner ads every 48 hours",
      "Animated profile borders and picture frames",
      "Permanent Supporter achievement in-game",
      "Even higher daily Ask Keir energy",
    ],
  },
  {
    id: "supporter-plus-plus",
    name: "Champion",
    price: "$19.99 / month",
    tagline: "Top-tier backing for players carrying the servers.",
    perks: [
      "Everything in Supporter+",
      "Exclusive Champion profile borders",
      "One custom NPP politician rename request",
      "Top placement on the Supporter Wall",
      "Maximum daily Ask Keir energy",
    ],
  },
];

export function SupportModal({
  onClose,
  allowExternalCheckout = false,
}: {
  onClose: () => void;
  allowExternalCheckout?: boolean;
}): JSX.Element {
  return (
    <div className="support-backdrop" role="dialog" aria-modal="true" aria-labelledby="support-modal-title">
      <div className="support-sheet">
        <header className="support-header">
          <h2 id="support-modal-title">Support the game</h2>
          <button type="button" className="support-close" onClick={onClose} aria-label="Close">
            Done
          </button>
        </header>
        <p className="support-intro">
          Optional monthly support helps fund servers and ongoing development. Perks apply to your A House Divided account automatically.
        </p>
        <div className="support-tiers">
          {PLANS.map((plan) => (
            <section
              key={plan.id}
              className={plan.highlighted ? "support-tier support-tier-featured" : "support-tier"}
            >
              <div className="support-tier-head">
                <div>
                  <h3>{plan.name}</h3>
                  <p className="support-tagline">{plan.tagline}</p>
                </div>
                <span className="support-price">{plan.price}</span>
              </div>
              <ul className="support-perks">
                {plan.perks.map((perk) => (
                  <li key={perk}>{perk}</li>
                ))}
              </ul>
            </section>
          ))}
        </div>
        {allowExternalCheckout && (
          <div className="support-footer">
            <a
              className="support-cta"
              href="https://www.patreon.com/cw/AHouseDivided"
              target="_blank"
              rel="noopener noreferrer"
            >
              Support on Patreon
            </a>
            <a
              className="support-cta support-cta-secondary"
              href="https://lakesidegames.net/supporters"
              target="_blank"
              rel="noopener noreferrer"
            >
              Compare supporter plans
            </a>
            <a
              className="support-link"
              href="https://lakesidegames.net/account"
              target="_blank"
              rel="noopener noreferrer"
            >
              Manage membership
            </a>
          </div>
        )}
      </div>
    </div>
  );
}
