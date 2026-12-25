import {
  createContext,
  FunctionComponent,
  useCallback,
  useEffect,
  useState,
} from 'react';

import { BASE_PATH } from '../utils';

type Branding = {
  title: string;
  logo: string;
};

// What shipped before branding was configurable. An empty value in the config
// means "use these", so an admin can clear a custom value without the server
// having to tell unset apart from cleared.
const DEFAULT_TITLE = 'YAADE';
const DEFAULT_LOGO_URL = 'yaade-icon.png';

const EMPTY_BRANDING: Branding = { title: '', logo: '' };

// Captured on first use rather than hardcoded: index.html is rewritten at build
// time when the app is served under a base path, so whatever the document
// started with is the only reliable "no custom favicon" value.
let defaultFaviconHref: string | null = null;

function assetUrl(logo: string): string {
  return BASE_PATH + 'api/assets/' + encodeURIComponent(logo);
}

type BrandingContextType = {
  branding: Branding;
  title: string;
  logoUrl: string;
  setBranding: (branding: Branding) => void;
};

const BrandingContext = createContext<BrandingContextType>({
  branding: EMPTY_BRANDING,
  title: DEFAULT_TITLE,
  logoUrl: DEFAULT_LOGO_URL,
  setBranding: () => {},
});

const BrandingProvider: FunctionComponent = ({ children }) => {
  const [branding, setBranding] = useState<Branding>(EMPTY_BRANDING);

  const title = branding.title || DEFAULT_TITLE;
  const logoUrl = branding.logo ? assetUrl(branding.logo) : DEFAULT_LOGO_URL;

  useEffect(() => {
    let cancelled = false;
    async function fetchBranding() {
      try {
        const response = await fetch(BASE_PATH + 'api/branding');
        if (response.status !== 200) return;
        const result = await response.json();
        if (!cancelled) {
          setBranding({ title: result.title ?? '', logo: result.logo ?? '' });
        }
      } catch (e) {
        // NOTE: branding is cosmetic and this runs on every page load, including
        // the login page. A failure keeps the built-in defaults silently rather
        // than greeting everyone with an error toast.
      }
    }
    fetchBranding();
    return () => {
      cancelled = true;
    };
  }, []);

  useEffect(() => {
    document.title = title;
  }, [title]);

  useEffect(() => {
    let link = document.querySelector("link[rel~='icon']") as HTMLLinkElement | null;
    if (!link) {
      link = document.createElement('link');
      link.rel = 'icon';
      document.head.appendChild(link);
    }
    if (defaultFaviconHref === null) {
      defaultFaviconHref = link.getAttribute('href') ?? '';
    }
    link.href = branding.logo ? assetUrl(branding.logo) : defaultFaviconHref;
  }, [branding.logo]);

  const updateBranding = useCallback((updated: Branding) => {
    setBranding(updated);
  }, []);

  return (
    <BrandingContext.Provider
      value={{ branding, title, logoUrl, setBranding: updateBranding }}
    >
      {children}
    </BrandingContext.Provider>
  );
};

export { BrandingContext, DEFAULT_LOGO_URL, DEFAULT_TITLE };
export type { Branding };

export default BrandingProvider;
