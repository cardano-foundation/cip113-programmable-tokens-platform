package org.cardanofoundation.cip113.service;

import com.bloxbean.cardano.client.api.exception.ApiException;
import com.bloxbean.cardano.client.api.model.Utxo;
import com.bloxbean.cardano.client.backend.blockfrost.service.BFBackendService;
import com.bloxbean.cardano.yaci.store.utxo.storage.impl.model.UtxoId;
import com.bloxbean.cardano.yaci.store.utxo.storage.impl.repository.UtxoRepository;
import com.easy1staking.cardano.util.UtxoUtil;
import org.cardanofoundation.cip113.model.bootstrap.ProtocolBootstrapParams;
import jakarta.annotation.Nullable;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.data.domain.Pageable;
import org.springframework.stereotype.Service;

import java.nio.charset.StandardCharsets;
import java.util.Collection;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.ConcurrentHashMap;

@Service
@RequiredArgsConstructor
@Slf4j
public class UtxoProvider {

    private final BFBackendService bfBackendService;

    @Nullable
    private final UtxoRepository utxoRepository;

    /** This backend's own chain index, queried by asset. See {@link LocalAssetUtxoRepository}. */
    private final org.cardanofoundation.cip113.repository.LocalAssetUtxoRepository localAssetUtxoRepository;

    /**
     * The chain's current tip slot, or empty when the backend cannot answer.
     *
     * <p>Exists so a transaction's validity bound can be expressed as "tip + N slots"
     * rather than by translating a wall-clock instant through an era history. The two are
     * equivalent on a public network, but only the former works on a devnet: a devnet's
     * genesis is minutes old and starts in Conway, so no era history is available to
     * translate against and every TTL comes out past the node's horizon.
     */
    public Optional<Long> currentTipSlot() {
        try {
            var latest = bfBackendService.getBlockService().getLatestBlock();
            if (latest.isSuccessful() && latest.getValue() != null) {
                return Optional.of(latest.getValue().getSlot());
            }
        } catch (Exception e) {
            log.debug("could not read the chain tip: {}", e.toString());
        }
        return Optional.empty();
    }

    public Optional<Utxo> findUtxo(String txHash, int outputIndex) {

        if (utxoRepository == null) {
            try {
                var utxoResult = bfBackendService.getUtxoService().getTxOutput(txHash, outputIndex);
                if (utxoResult.isSuccessful()) {
                    return Optional.of(utxoResult.getValue());
                } else {
                    return Optional.empty();
                }
            } catch (ApiException e) {
                throw new RuntimeException(e);
            }
        } else {
            return utxoRepository.findById(UtxoId.builder()
                            .txHash(txHash)
                            .outputIndex(outputIndex)
                            .build())
                    .map(UtxoUtil::toUtxo);
        }

    }

    /** Locate the alpha.4 IssuanceCborHex state by its one-shot NFT, not by an
     * unverified output position in the bootstrap transaction. */
    public Optional<Utxo> findIssuanceCborHexUtxo(ProtocolBootstrapParams deployment) {
        String assetNameHex = com.bloxbean.cardano.client.util.HexUtil.encodeHexString(
                "IssuanceCborHex".getBytes(StandardCharsets.UTF_8));
        String unit = deployment.issuance().policyId() + assetNameHex;

        Optional<Utxo> indexed = findUtxoByAsset(deployment.issuance().policyId(), assetNameHex);
        if (indexed.isPresent()) {
            return indexed;
        }

        // Yaci Store currently exposes the UTxO itself but can return an empty result from
        // /assets/{unit}/addresses. Alpha.4's bootstrap topology records the state transaction
        // and emits IssuanceCborHex at output 2, so use that as a discovery fallback only after
        // verifying the NFT identity. This is deliberately not a blind positional lookup.
        return findUtxo(deployment.txHash(), 2)
                .filter(utxo -> utxo.getAmount().stream()
                        .anyMatch(amount -> unit.equalsIgnoreCase(amount.getUnit())
                                && amount.getQuantity().signum() > 0));
    }

    public List<Utxo> findUtxos(String address) {

        if (utxoRepository == null) {
            return getBlockfrostUtxos(address);
        } else {
            var utxos = utxoRepository.findUnspentByOwnerAddr(address, Pageable.unpaged())
                    .stream()
                    .flatMap(Collection::stream)
                    .map(UtxoUtil::toUtxo)
                    .toList();

            if (utxos.isEmpty()) {
                log.info("No UTxos found for address {}", address);
                // falling back on blockfrost if indexer is behind
                return getBlockfrostUtxos(address);
            } else {
                return utxos;
            }

        }

    }

    /** Fetch UTxOs straight from Blockfrost, bypassing the YACI cache — used by paths
     *  that cannot tolerate stale indexer state (e.g. the autonomous root-sync job). */
    public List<Utxo> findUtxosFromBlockfrost(String address) {
        return getBlockfrostUtxos(address);
    }

    /** Complete current-unspent address view for one-shot bootstrap selection.
     *  A truncated first page could hide a safe retry input. Any incomplete or
     *  failed lookup throws so registration cannot infer availability. */
    public List<Utxo> findAllCurrentUtxosFromBlockfrost(String address) {
        List<Utxo> result = new java.util.ArrayList<>();
        try {
            for (int page = 1; page <= 100; page++) {
                var response = bfBackendService.getUtxoService().getUtxos(address, 100, page);
                if (response.code() == 404 && page == 1) return List.of();
                if (!response.isSuccessful() || response.getValue() == null)
                    throw new IllegalStateException("current UTxO lookup failed at page " + page);
                var batch = response.getValue();
                result.addAll(batch);
                if (batch.size() < 100) return result;
            }
            throw new IllegalStateException("current UTxO lookup exceeded 100 pages");
        } catch (ApiException e) {
            throw new IllegalStateException("current UTxO lookup failed", e);
        }
    }

    private List<Utxo> getBlockfrostUtxos(String address) {
        try {
            var utxoResult = bfBackendService.getUtxoService().getUtxos(address, 100, 1);
            if (utxoResult.isSuccessful()) {
                return utxoResult.getValue();
            } else {
                if (utxoResult.code() == 404) {
                    log.debug("No UTxOs at address {} (404)", address);
                } else {
                    log.warn("Blockfrost UTxO lookup failed for address {}: {}", address, utxoResult.getResponse());
                }
                return List.of();
            }
        } catch (ApiException e) {
            throw new RuntimeException(e);
        }
    }

    public List<Utxo> findUtxosByPaymentPkh(String paymentPkh) {

        if (utxoRepository == null) {
            throw new RuntimeException("Unsupported");
        } else {
            return utxoRepository.findUnspentByOwnerPaymentCredential(paymentPkh, Pageable.unpaged())
                    .stream()
                    .flatMap(Collection::stream)
                    .map(UtxoUtil::toUtxo)
                    .toList();
        }

    }

    /**
     * Find UTxOs by stake credential (delegation credential).
     * For programmable tokens, the user's payment PKH is used as the stake credential.
     *
     * @param stakePkh The stake key hash / delegation credential
     * @return List of UTxOs with this stake credential
     */
    public List<Utxo> findUtxosByStakePkh(String stakePkh) {

        if (utxoRepository == null) {
            throw new RuntimeException("Unsupported - requires local UTXO repository");
        } else {
            return utxoRepository.findUnspentByOwnerStakeCredential(stakePkh, Pageable.unpaged())
                    .stream()
                    .flatMap(Collection::stream)
                    .map(UtxoUtil::toUtxo)
                    .toList();
        }

    }

    /**
     * Find UTxOs containing tokens from a given policy ID.
     * Uses Blockfrost Asset API to locate addresses holding the policy's assets,
     * then retrieves UTxOs at those addresses.
     *
     * @param policyId The minting policy ID
     * @return List of UTxOs containing tokens from this policy
     */
    public List<Utxo> findUtxosByPolicy(String policyId) {
        try {
            var assetService = bfBackendService.getAssetService();

            var assetsResult = assetService.getAllPolicyAssets(policyId);
            if (!assetsResult.isSuccessful() || assetsResult.getValue().isEmpty()) {
                log.warn("No assets found for policy: {}", policyId);
                return List.of();
            }

            var firstAssetUnit = assetsResult.getValue().getFirst().getAsset();

            var addressesResult = assetService.getAssetAddresses(firstAssetUnit, 1, 1);
            if (!addressesResult.isSuccessful() || addressesResult.getValue().isEmpty()) {
                log.warn("No addresses found for asset: {}", firstAssetUnit);
                return List.of();
            }

            var address = addressesResult.getValue().getFirst().getAddress();

            var utxoResult = bfBackendService.getUtxoService().getUtxos(address, firstAssetUnit, 100, 1);
            if (utxoResult.isSuccessful()) {
                return utxoResult.getValue();
            }

            log.warn("No UTxOs found for asset {} at address {}", firstAssetUnit, address);
            return List.of();

        } catch (Exception e) {
            throw new RuntimeException("Failed to find UTxOs by policy: " + policyId, e);
        }
    }

    /** Find the UTxO holding the specific NFT {@code (policyId, assetNameHex)}.
     *
     *  <p>Unlike {@link #findUtxosByPolicy} which only looks at the first asset
     *  under a policy (and therefore misses linked-list node NFTs whose policy
     *  also has a root NFT), this helper goes straight to the asset's
     *  Blockfrost record, finds the single address holding it, and returns the
     *  matching UTxO. Used by the admin-action handlers to resolve specific
     *  power-user / denylist nodes by their unique asset name.
     *
     *  @return the UTxO holding the NFT, or {@link Optional#empty()} if the
     *          asset isn't indexed yet or has no on-chain holder. */
    public Optional<Utxo> findUtxoByAsset(String policyId, String assetNameHex) {
        String unit = policyId + assetNameHex.toLowerCase();

        // Local index FIRST. This backend writes address_utxo itself from the node it is
        // synced to, so it can answer "who holds this unit?" on every network — including a
        // devnet, where the Blockfrost-compatible asset index cannot: yaci-store returns
        // `200 []` for /assets/{unit}/addresses and has no /assets/{unit} at all. Because an
        // empty-but-successful response is indistinguishable from a confirmed absence, that
        // path reported assets sitting in a block as "not on chain" — see
        // LocalAssetUtxoRepository for the full account.
        //
        // Preferring local over remote also removes a network round trip from the hot path
        // and keeps the answer consistent with the UTxO set the builders are already using
        // via HybridUtxoSupplier.
        //
        // ⛔ BUT ASK IT AT AN ADDRESS WHENEVER ONE IS KNOWN. yaci-store has no index on
        // address_utxo.amounts, so the unscoped by-unit query is a sequential scan of every UTxO
        // since the sync start: measured 2026-12-07 at 21-63 s per call on preprod, and mainnet's
        // table is far larger. owner_addr IS indexed. So: find the holder address first — from
        // where this unit was last seen, else from one remote asset-index call — and ask the
        // local index at that address. The address is only a shortcut: on any miss, everything
        // below runs exactly as it did before.
        Optional<Utxo> atHolder = findAtKnownHolder(unit);
        if (atHolder.isPresent()) {
            return atHolder;
        }

        Optional<Utxo> local = findUnspentHoldingUnitLocally(unit);
        if (local.isPresent()) {
            remember(unit, local.get().getAddress());
            return local;
        }

        return findUtxoByAssetViaAssetIndex(unit, policyId, assetNameHex);
    }

    /**
     * Where each unit was last found, by holder address. Only ever a hint for
     * {@link #findAtKnownHolder}: a stale entry costs one indexed miss and is dropped.
     */
    private final Map<String, String> holderAddressByUnit = new ConcurrentHashMap<>();

    /** Plenty for every NFT this backend tracks; a bound only so an unexpected caller cannot grow it forever. */
    private static final int MAX_REMEMBERED_HOLDERS = 10_000;

    /**
     * The local UTxO holding {@code unit} at the address it was last seen at, or else at the
     * address the remote asset index reports — both answered by an indexed {@code owner_addr}
     * lookup rather than a table scan. Empty when neither address yields it; the caller then
     * takes the unscoped path.
     *
     * <p>For a unit held in several UTxOs this answers from one holder address rather than
     * the newest holder anywhere. Every caller looks up an NFT, which has one holder.
     */
    private Optional<Utxo> findAtKnownHolder(String unit) {
        if (localAssetUtxoRepository == null) {
            return Optional.empty();
        }
        String remembered = holderAddressByUnit.get(unit);
        if (remembered != null) {
            Optional<Utxo> hit = findUnspentHoldingUnitAt(remembered, unit);
            if (hit.isPresent()) {
                return hit;
            }
            holderAddressByUnit.remove(unit, remembered);
        }
        String reported = holderAddressFromAssetIndex(unit);
        if (reported != null && !reported.equals(remembered)) {
            Optional<Utxo> hit = findUnspentHoldingUnitAt(reported, unit);
            if (hit.isPresent()) {
                remember(unit, reported);
                return hit;
            }
        }
        return Optional.empty();
    }

    /** The first holder address the remote asset index reports, or null when it reports none or fails. */
    private String holderAddressFromAssetIndex(String unit) {
        try {
            var result = bfBackendService.getAssetService().getAssetAddresses(unit, 1, 1);
            if (result.isSuccessful() && result.getValue() != null && !result.getValue().isEmpty()) {
                return result.getValue().getFirst().getAddress();
            }
        } catch (Exception e) {
            log.debug("asset index could not report a holder for {}: {}", unit, e.toString());
        }
        return null;
    }

    private void remember(String unit, String address) {
        if (address == null) {
            return;
        }
        if (holderAddressByUnit.size() >= MAX_REMEMBERED_HOLDERS) {
            holderAddressByUnit.clear();
        }
        holderAddressByUnit.put(unit, address);
    }

    private Optional<Utxo> findUnspentHoldingUnitAt(String address, String unit) {
        try {
            var rows = localAssetUtxoRepository.findUnspentHoldingUnitAt(address, unitJson(unit));
            return rows.isEmpty() ? Optional.empty() : Optional.of(UtxoUtil.toUtxo(rows.getFirst()));
        } catch (Exception e) {
            log.warn("local by-unit lookup for {} at {} failed: {}", unit, address, e.getMessage());
            return Optional.empty();
        }
    }

    private static String unitJson(String unit) {
        return "[{\"unit\":\"" + unit + "\"}]";
    }

    /**
     * Ask this backend's own chain index which unspent UTxO holds {@code unit}.
     *
     * <p>Returns empty when the repository is absent (tests construct {@code UtxoProvider}
     * without one) or when the index genuinely has no such UTxO — in the latter case the
     * caller falls through to the remote asset index, which covers the window where this
     * backend is still syncing but a remote indexer is already ahead.
     *
     * <p>⚠ A sequential scan of {@code address_utxo} — see {@link #findUtxoByAsset}. Reached
     * only when no holder address yielded the unit.
     */
    private Optional<Utxo> findUnspentHoldingUnitLocally(String unit) {
        if (localAssetUtxoRepository == null) {
            return Optional.empty();
        }
        try {
            var rows = localAssetUtxoRepository.findUnspentHoldingUnit(unitJson(unit));
            if (rows.isEmpty()) {
                return Optional.empty();
            }
            // Ordered by slot DESC, so the newest wins. For a one-shot NFT there is only ever
            // one unspent holder; ordering matters only if an index lag briefly shows two.
            return Optional.of(UtxoUtil.toUtxo(rows.getFirst()));
        } catch (Exception e) {
            log.warn("local by-unit lookup for {} failed, falling back to the asset index: {}",
                    unit, e.getMessage());
            return Optional.empty();
        }
    }

    /** The original Blockfrost asset-index path: unit -> holding address -> that address's UTxOs. */
    private Optional<Utxo> findUtxoByAssetViaAssetIndex(String unit, String policyId, String assetNameHex) {
        try {
            var addressesResult = bfBackendService.getAssetService().getAssetAddresses(unit, 1, 1);
            if (!addressesResult.isSuccessful() || addressesResult.getValue() == null
                    || addressesResult.getValue().isEmpty()) {
                log.debug("findUtxoByAsset({}): no addresses found for asset", unit);
                return Optional.empty();
            }
            String address = addressesResult.getValue().getFirst().getAddress();

            var utxosResult = bfBackendService.getUtxoService().getUtxos(address, unit, 100, 1);
            if (!utxosResult.isSuccessful() || utxosResult.getValue() == null
                    || utxosResult.getValue().isEmpty()) {
                log.debug("findUtxoByAsset({}): no UTxOs found at {}", unit, address);
                return Optional.empty();
            }
            // Blockfrost can return more than one UTxO at the address that
            // contains the unit. The linked-list invariant guarantees the NFT
            // is unique (quantity == 1 in exactly one UTxO), so the first hit
            // that actually contains the asset is the right one.
            for (Utxo u : utxosResult.getValue()) {
                boolean hasAsset = u.getAmount().stream()
                        .anyMatch(a -> unit.equalsIgnoreCase(a.getUnit()));
                if (hasAsset) return Optional.of(u);
            }
            return Optional.empty();
        } catch (Exception e) {
            log.warn("findUtxoByAsset({}, {}) failed: {}", policyId, assetNameHex, e.getMessage());
            return Optional.empty();
        }
    }

    /**
     * Tri-state answer to "does this asset exist on chain right now".
     *
     * <p>{@link #findUtxoByAsset} collapses every failure into {@link Optional#empty()}, which is
     * indistinguishable from a confirmed absence. That is fine for a lookup whose caller only
     * wants to spend the UTxO if it happens to be there, and wrong for a caller deciding whether
     * to <em>mint</em> something that must exist at most once: a throttled or unreachable
     * Blockfrost would read as "not minted yet" and authorise a duplicate.
     */
    public enum AssetPresence {
        /** The chain has this asset. */
        PRESENT,
        /** The chain positively does not have this asset. */
        ABSENT,
        /** The lookup could not be completed — this is NOT evidence of absence. */
        UNKNOWN
    }

    /**
     * Whether {@code (policyId, assetNameHex)} exists on chain, distinguishing a confirmed
     * absence from a lookup that could not be completed.
     *
     * <p>Existence is answered from the asset's address records rather than from a UTxO scan:
     * an asset Blockfrost knows the holders of exists, whether or not a subsequent UTxO query
     * agrees. A 404 is Blockfrost's positive statement that it has never indexed the asset and
     * is the only failure mapped to {@link AssetPresence#ABSENT}; every other non-2xx, and every
     * transport failure, is {@link AssetPresence#UNKNOWN}.
     */
    public AssetPresence assetPresence(String policyId, String assetNameHex) {
        String unit = policyId + assetNameHex.toLowerCase();
        try {
            var addressesResult = bfBackendService.getAssetService().getAssetAddresses(unit, 1, 1);
            if (addressesResult.isSuccessful()) {
                var holders = addressesResult.getValue();
                return holders == null || holders.isEmpty()
                        ? AssetPresence.ABSENT : AssetPresence.PRESENT;
            }
            if (addressesResult.code() == 404) {
                log.debug("assetPresence({}): 404, asset has never been indexed", unit);
                return AssetPresence.ABSENT;
            }
            log.warn("assetPresence({}): lookup failed with HTTP {} ({}) — reporting UNKNOWN, "
                     + "NOT absence", unit, addressesResult.code(), addressesResult.getResponse());
            return AssetPresence.UNKNOWN;
        } catch (Exception e) {
            log.warn("assetPresence({}) threw {} — reporting UNKNOWN, NOT absence",
                    unit, e.toString());
            return AssetPresence.UNKNOWN;
        }
    }
}
