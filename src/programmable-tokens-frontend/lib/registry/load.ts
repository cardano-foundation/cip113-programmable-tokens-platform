/**
 * Loading the registry: two calls for the list, then one per token, and the one that can silently lie.
 *
 * `/registry/nodes/all` is keyed by a numeric `protocolParamsId` that no other part of this app
 * holds — everything else uses `protocolTxHash`. `/registry/protocols` is the only response
 * carrying both, so it is fetched first purely to translate. A wrong id does not error there; it
 * returns an empty list, which reads exactly like a protocol with nothing registered.
 *
 * Module and asset name come from `/token-context/{policyId}`, one call per token. Those are
 * fetched with `allSettled` on purpose: a token whose context is missing must still appear in the
 * registry, because the registry is the on-chain truth and the context row is a database
 * convenience. It shows as unlabelled rather than vanishing.
 *
 * ⚠ THE LIST DOES NOT WAIT FOR THE CONTEXTS. They are the slow part — on preprod 132 of them took
 * 87 s (2026-12-07), because each rwa-token and CIP-68 context reads chain state — and the list
 * itself is ready after two calls. So `loadRegistryNodes` returns the list with every context
 * pending, and `loadContexts` fills them in a few at a time, in list order, so the rows on screen
 * fill first and the backend is never handed the whole registry at once.
 */
import { getRegistryProtocols, getRegistryNodes, protocolParamsIdFor } from '../api/registry';
import { getTokenContext } from '../api/protocol';
import { walkRegistry, tokensOf, type WalkResult } from './walk';
import { moduleLabel, type ModuleLabel } from './modules';
import type { RegistryNode } from './types';
import type { TokenContext } from '@/types/protocol';

export interface RegistryEntry {
  node: RegistryNode;
  /** Absent when the backend has no row for this token — not an error. */
  context: TokenContext | null;
  /** True until this token's context request has settled, either way. */
  contextPending: boolean;
  label: ModuleLabel;
  /** True when the walk never reached this node. */
  orphaned: boolean;
}

export interface RegistryView {
  protocolParamsId: number;
  registryNodePolicyId: string;
  walk: WalkResult;
  /** In LIST order — the order `next` gives. */
  entries: RegistryEntry[];
  /** How many token contexts failed to load. Shown, not swallowed. */
  contextFailures: number;
}

/** The list itself: two calls, no per-token work. Every entry starts with its context pending. */
export async function loadRegistryNodes(protocolTxHash: string | undefined): Promise<RegistryView> {
  const protocols = await getRegistryProtocols();
  const protocolParamsId = protocolParamsIdFor(protocols, protocolTxHash);
  const protocol = protocols.find((p) => p.protocolParamsId === protocolParamsId)!;

  const nodes = await getRegistryNodes(protocolParamsId);
  const walk = walkRegistry(nodes);

  // Orphans are nodes the walk never reached. They still belong on the page — hiding a node
  // because the chain does not reach it would hide exactly the thing worth seeing.
  const reachable = tokensOf(walk);
  const orphans = nodes.filter(
    (n) => !walk.reached.has(n.key) && n.key !== '' && n.key !== 'ff'.repeat(30),
  );
  const listed = [...reachable, ...orphans];

  return {
    protocolParamsId,
    registryNodePolicyId: protocol.registryNodePolicyId,
    walk,
    entries: listed.map((node) => ({
      node,
      context: null,
      contextPending: true,
      label: moduleLabel(undefined),
      orphaned: !walk.reached.has(node.key),
    })),
    contextFailures: 0,
  };
}

/** How many context requests are in flight at once. */
const CONTEXT_CONCURRENCY = 4;

/**
 * Fetch each token's context, at most {@link CONTEXT_CONCURRENCY} at a time and in the order
 * given, reporting each as it settles. A failure is reported, never thrown: the row stays, as
 * unlabelled. `isCancelled` stops new requests once the caller has moved on (a reload).
 */
export async function loadContexts(
  policyIds: readonly string[],
  onSettled: (policyId: string, context: TokenContext | null) => void,
  isCancelled: () => boolean = () => false,
): Promise<void> {
  let next = 0;
  const worker = async () => {
    while (next < policyIds.length && !isCancelled()) {
      const policyId = policyIds[next++];
      let context: TokenContext | null = null;
      try {
        context = await getTokenContext(policyId);
      } catch {
        context = null;
      }
      if (!isCancelled()) onSettled(policyId, context);
    }
  };
  await Promise.all(Array.from({ length: Math.min(CONTEXT_CONCURRENCY, policyIds.length) }, worker));
}

/** `view` with one token's settled context applied. A null context counts as a failure. */
export function withContext(
  view: RegistryView,
  policyId: string,
  context: TokenContext | null,
): RegistryView {
  return {
    ...view,
    entries: view.entries.map((e) =>
      e.node.key === policyId
        ? { ...e, context, contextPending: false, label: moduleLabel(context?.moduleId) }
        : e,
    ),
    contextFailures: view.contextFailures + (context ? 0 : 1),
  };
}

/** Free-text match across the things someone would actually type. */
export function entryMatches(entry: RegistryEntry, query: string): boolean {
  if (!query) return true;
  const q = query.trim().toLowerCase();
  return (
    entry.node.key.toLowerCase().includes(q) ||
    entry.label.label.toLowerCase().includes(q) ||
    (entry.context?.assetName ?? '').toLowerCase().includes(q) ||
    (entry.context?.moduleId ?? '').toLowerCase().includes(q)
  );
}
