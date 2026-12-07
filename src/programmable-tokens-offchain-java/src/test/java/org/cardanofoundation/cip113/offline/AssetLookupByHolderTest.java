package org.cardanofoundation.cip113.offline;

import com.bloxbean.cardano.client.api.model.Result;
import com.bloxbean.cardano.client.backend.api.AssetService;
import com.bloxbean.cardano.client.backend.blockfrost.service.BFBackendService;
import com.bloxbean.cardano.client.backend.model.AssetAddress;
import com.bloxbean.cardano.yaci.store.common.domain.Amt;
import com.bloxbean.cardano.yaci.store.utxo.storage.impl.model.AddressUtxoEntity;
import org.cardanofoundation.cip113.repository.LocalAssetUtxoRepository;
import org.cardanofoundation.cip113.service.UtxoProvider;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.mockito.Mockito;

import java.math.BigInteger;
import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;

/**
 * {@code findUtxoByAsset} asks the local index at the holder's address, not across the whole table.
 *
 * <p>yaci-store has no index on {@code address_utxo.amounts}, so the unscoped by-unit query is a
 * sequential scan of every UTxO since the sync start — 21-63 s per call on preprod. These pin that
 * the scan is reached only when no holder address yields the unit, and that a stale or wrong
 * address never changes the answer, only how it is found.
 */
class AssetLookupByHolderTest {

    private static final String POLICY = "ab".repeat(28);
    private static final String NAME = "4753";
    private static final String UNIT = POLICY + NAME;
    private static final String UNIT_JSON = "[{\"unit\":\"" + UNIT + "\"}]";
    private static final String HOLDER = "addr_test1wholder";
    private static final String OTHER = "addr_test1wother";

    private AssetService assets;
    private LocalAssetUtxoRepository local;
    private UtxoProvider provider;

    @BeforeEach
    void setUp() {
        var backend = Mockito.mock(BFBackendService.class);
        assets = Mockito.mock(AssetService.class);
        Mockito.when(backend.getAssetService()).thenReturn(assets);
        local = Mockito.mock(LocalAssetUtxoRepository.class);
        provider = new UtxoProvider(backend, null, local);
    }

    @Test
    void coldLookupAsksTheAssetIndexForTheHolderThenTheLocalIndexAtThatAddressOnly() throws Exception {
        reportHolder(HOLDER);
        Mockito.when(local.findUnspentHoldingUnitAt(HOLDER, UNIT_JSON)).thenReturn(List.of(row("11", HOLDER)));

        var found = provider.findUtxoByAsset(POLICY, NAME);

        assertThat(found).hasValueSatisfying(u -> assertThat(u.getTxHash()).isEqualTo("11".repeat(32)));
        Mockito.verify(local, Mockito.never()).findUnspentHoldingUnit(anyString());
    }

    @Test
    void aRememberedHolderIsAskedFirstWithNoRemoteCall() throws Exception {
        reportHolder(HOLDER);
        Mockito.when(local.findUnspentHoldingUnitAt(HOLDER, UNIT_JSON)).thenReturn(List.of(row("11", HOLDER)));
        provider.findUtxoByAsset(POLICY, NAME);
        Mockito.clearInvocations(assets);

        assertThat(provider.findUtxoByAsset(POLICY, NAME)).isPresent();

        Mockito.verify(assets, Mockito.never()).getAssetAddresses(anyString(), anyInt(), anyInt());
        Mockito.verify(local, Mockito.never()).findUnspentHoldingUnit(anyString());
    }

    @Test
    void whenTheHolderAddressYieldsNothingTheUnscopedPathRunsAsBefore() throws Exception {
        // The remote index says HOLDER, the local index has it somewhere else (it lags, or the
        // remote does). The answer must be what the unscoped lookup gives — exactly as before.
        reportHolder(HOLDER);
        Mockito.when(local.findUnspentHoldingUnitAt(HOLDER, UNIT_JSON)).thenReturn(List.of());
        Mockito.when(local.findUnspentHoldingUnit(UNIT_JSON)).thenReturn(List.of(row("22", OTHER)));

        var found = provider.findUtxoByAsset(POLICY, NAME);

        assertThat(found).hasValueSatisfying(u -> assertThat(u.getTxHash()).isEqualTo("22".repeat(32)));
        Mockito.verify(local).findUnspentHoldingUnit(UNIT_JSON);

        // ...and where it was actually found is what the next lookup asks first.
        Mockito.when(local.findUnspentHoldingUnitAt(OTHER, UNIT_JSON)).thenReturn(List.of(row("22", OTHER)));
        Mockito.clearInvocations(local);
        assertThat(provider.findUtxoByAsset(POLICY, NAME)).isPresent();
        Mockito.verify(local).findUnspentHoldingUnitAt(OTHER, UNIT_JSON);
        Mockito.verify(local, Mockito.never()).findUnspentHoldingUnit(anyString());
    }

    @Test
    void aRememberedHolderThatNoLongerHasItIsDroppedAndTheLookupStartsOver() throws Exception {
        reportHolder(HOLDER);
        Mockito.when(local.findUnspentHoldingUnitAt(HOLDER, UNIT_JSON)).thenReturn(List.of(row("11", HOLDER)));
        provider.findUtxoByAsset(POLICY, NAME);

        // It moved: the remembered address is now empty and the remote index reports the new one.
        Mockito.when(local.findUnspentHoldingUnitAt(HOLDER, UNIT_JSON)).thenReturn(List.of());
        reportHolder(OTHER);
        Mockito.when(local.findUnspentHoldingUnitAt(OTHER, UNIT_JSON)).thenReturn(List.of(row("33", OTHER)));

        var found = provider.findUtxoByAsset(POLICY, NAME);

        assertThat(found).hasValueSatisfying(u -> assertThat(u.getTxHash()).isEqualTo("33".repeat(32)));
        Mockito.verify(local, Mockito.never()).findUnspentHoldingUnit(anyString());
    }

    @Test
    void anAssetIndexWithNoAnswerFallsBackToTheUnscopedLocalLookup() throws Exception {
        // A devnet's Blockfrost-compatible index answers 200 [] — the reason the local index exists.
        Mockito.when(assets.getAssetAddresses(eq(UNIT), anyInt(), anyInt()))
                .thenReturn(Result.success("ok").withValue(List.of()));
        Mockito.when(local.findUnspentHoldingUnit(UNIT_JSON)).thenReturn(List.of(row("44", HOLDER)));

        assertThat(provider.findUtxoByAsset(POLICY, NAME))
                .hasValueSatisfying(u -> assertThat(u.getTxHash()).isEqualTo("44".repeat(32)));
        Mockito.verify(local, Mockito.never()).findUnspentHoldingUnitAt(anyString(), anyString());
    }

    private void reportHolder(String address) throws Exception {
        var holder = new AssetAddress();
        holder.setAddress(address);
        holder.setQuantity("1");
        Mockito.when(assets.getAssetAddresses(eq(UNIT), anyInt(), anyInt()))
                .thenReturn(Result.success("ok").withValue(List.of(holder)));
    }

    private static AddressUtxoEntity row(String txByte, String address) {
        var entity = new AddressUtxoEntity();
        entity.setTxHash(txByte.repeat(32));
        entity.setOutputIndex(0);
        entity.setOwnerAddr(address);
        entity.setAmounts(List.of(
                Amt.builder().unit("lovelace").quantity(BigInteger.valueOf(2_000_000)).build(),
                Amt.builder().unit(UNIT).policyId(POLICY).assetName(NAME).quantity(BigInteger.ONE).build()));
        return entity;
    }
}
