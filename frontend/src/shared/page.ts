import { createElement, lazy, useState, type ComponentProps, type ComponentType } from 'react';

/**
 * A page split into its own file. React keeps a "Loading…" fallback on screen for at least 300 ms, and `lazy` shows
 * one even for downloaded code. Once `preload` has finished, the page renders at once, so its data loads sooner.
 */
export function splitPage<T extends ComponentType<any>>(load: () => Promise<{ default: T }>) {
  let loaded: T | undefined;
  const fetchPage = () => load().then((module) => { loaded = module.default; return module; });
  const Lazy = lazy(fetchPage);
  function Page(props: ComponentProps<T>) {
    // Chosen once: swapping components later would remount the page and lose anything typed.
    const [View] = useState<ComponentType<any>>(() => loaded ?? Lazy);
    return createElement(View, props);
  }
  /** Never fails: a page that could not be downloaded is tried again when it is opened. */
  return Object.assign(Page, { preload: () => fetchPage().then(() => {}, () => {}) });
}
