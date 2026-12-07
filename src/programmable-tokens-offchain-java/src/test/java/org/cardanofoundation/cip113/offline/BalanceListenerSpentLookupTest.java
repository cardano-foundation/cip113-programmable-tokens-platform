package org.cardanofoundation.cip113.offline;

import com.bloxbean.cardano.client.address.AddressProvider;
import com.bloxbean.cardano.client.address.Credential;
import com.bloxbean.cardano.client.common.model.Networks;
import com.bloxbean.cardano.client.transaction.spec.Value;
import com.bloxbean.cardano.client.util.HexUtil;
import com.bloxbean.cardano.yaci.core.model.Amount;
import com.bloxbean.cardano.yaci.core.model.TransactionBody;
import com.bloxbean.cardano.yaci.core.model.TransactionInput;
import com.bloxbean.cardano.yaci.core.model.TransactionOutput;
import com.bloxbean.cardano.yaci.helper.model.Transaction;
import com.bloxbean.cardano.yaci.store.common.domain.Amt;
import com.bloxbean.cardano.yaci.store.events.EventMetadata;
import com.bloxbean.cardano.yaci.store.events.TransactionEvent;
import com.bloxbean.cardano.yaci.store.utxo.storage.impl.model.AddressUtxoEntity;
import com.bloxbean.cardano.yaci.store.utxo.storage.impl.model.UtxoId;
import com.bloxbean.cardano.yaci.store.utxo.storage.impl.repository.UtxoRepository;
import org.cardanofoundation.cip113.entity.ProtocolParamsEntity;
import org.cardanofoundation.cip113.repository.SpentInputUtxoRepository;
import org.cardanofoundation.cip113.service.BalanceEventListener;
import org.cardanofoundation.cip113.service.BalanceService;
import org.cardanofoundation.cip113.service.ProtocolParamsService;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import org.mockito.Mockito;

import java.math.BigInteger;
import java.util.Collection;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;

/**
 * The balance listener resolves a block's spent UTxOs in one query, not one per input.
 *
 * <p>Pins the three cases that batching could get wrong: an input from an earlier block is
 * resolved from the batch; an input produced earlier in the SAME block still falls back to a
 * per-input lookup, so its visibility timing is unchanged; an input that is not indexed at all
 * is skipped without a per-input lookup.
 */
class BalanceListenerSpentLookupTest {

    private static final String PLB_HASH = "aa".repeat(28);
    private static final String PLB_ADDR = AddressProvider.getBaseAddress(
            Credential.fromScript(HexUtil.decodeHexString(PLB_HASH)),
            Credential.fromKey(HexUtil.decodeHexString("bb".repeat(28))),
            Networks.preprod()).toBech32();
    private static final String OTHER_ADDR = AddressProvider.getEntAddress(
            Credential.fromKey(HexUtil.decodeHexString("cc".repeat(28))),
            Networks.preprod()).toBech32();

    private static final String PREV_TX = "01".repeat(32);
    private static final String TX1 = "02".repeat(32);
    private static final String TX2 = "03".repeat(32);
    private static final String UNINDEXED_TX = "04".repeat(32);

    @Test
    void resolvesSpentUtxosInOneQueryAndFallsBackOnlyForSameBlockOutputs() {
        var balanceService = Mockito.mock(BalanceService.class);
        Mockito.when(balanceService.getCurrentBalanceAsValue(anyString()))
                .thenReturn(Value.builder().coin(BigInteger.valueOf(100_000_000)).build());

        var protocolParamsService = Mockito.mock(ProtocolParamsService.class);
        Mockito.when(protocolParamsService.getAll())
                .thenReturn(List.of(ProtocolParamsEntity.builder().progLogicScriptHash(PLB_HASH).build()));

        var spentLookup = Mockito.mock(SpentInputUtxoRepository.class);
        // The batch sees only what earlier blocks wrote: both outputs of PREV_TX.
        Mockito.when(spentLookup.findByOutputIndexInAndTxHashIn(any(), any()))
                .thenReturn(List.of(utxo(PREV_TX, 0, PLB_ADDR, 5_000_000), utxo(PREV_TX, 1, OTHER_ADDR, 9_000_000)));

        var utxoRepository = Mockito.mock(UtxoRepository.class);
        Mockito.when(utxoRepository.findById(new UtxoId(TX1, 0)))
                .thenReturn(Optional.of(utxo(TX1, 0, PLB_ADDR, 3_000_000)));

        // TX1 spends PREV_TX#0 (PLB) and PREV_TX#1 (not PLB), sends 3 ADA back to PLB.
        // TX2 spends TX1#0 — produced in this same block — and an input that was never indexed.
        var tx1 = tx(TX1, inputs(in(PREV_TX, 0), in(PREV_TX, 1)), out(PLB_ADDR, 3_000_000));
        var tx2 = tx(TX2, inputs(in(TX1, 0), in(UNINDEXED_TX, 0)), out(OTHER_ADDR, 2_800_000));

        var listener = new BalanceEventListener(balanceService, protocolParamsService, utxoRepository, spentLookup);
        listener.processEvent(TransactionEvent.builder()
                .metadata(EventMetadata.builder().slot(1000L).block(10L).build())
                .transactions(List.of(tx1, tx2))
                .build());

        // One batch query covering every producing tx hash in the block, AND the spent output
        // indexes: address_utxo's primary key leads with output_index, so without them the
        // query cannot use it and scans the whole table.
        @SuppressWarnings("unchecked")
        ArgumentCaptor<Collection<Integer>> indexes = ArgumentCaptor.forClass(Collection.class);
        @SuppressWarnings("unchecked")
        ArgumentCaptor<Collection<String>> hashes = ArgumentCaptor.forClass(Collection.class);
        Mockito.verify(spentLookup, Mockito.times(1)).findByOutputIndexInAndTxHashIn(indexes.capture(), hashes.capture());
        assertThat(indexes.getValue()).containsExactlyInAnyOrder(0, 1);
        assertThat(hashes.getValue()).containsExactlyInAnyOrder(PREV_TX, TX1, UNINDEXED_TX);

        // Exactly one per-input lookup: the same-block output. The unindexed input gets none.
        Mockito.verify(utxoRepository, Mockito.times(1)).findById(any());
        Mockito.verify(utxoRepository).findById(new UtxoId(TX1, 0));

        // TX1 nets -2 ADA at the PLB address; TX2 nets -3 ADA (its input came from the fallback).
        @SuppressWarnings("unchecked")
        ArgumentCaptor<Map<String, String>> diff = ArgumentCaptor.forClass(Map.class);
        Mockito.verify(balanceService).append(eq(PLB_ADDR), eq(TX1), anyLong(), anyLong(), any(), any(), diff.capture());
        assertThat(diff.getValue()).containsEntry("lovelace", "-2000000");
        Mockito.verify(balanceService).append(eq(PLB_ADDR), eq(TX2), anyLong(), anyLong(), any(), any(), diff.capture());
        assertThat(diff.getValue()).containsEntry("lovelace", "-3000000");
        Mockito.verify(balanceService, Mockito.times(2))
                .append(anyString(), anyString(), anyLong(), anyLong(), any(), any(), any());
    }

    private static AddressUtxoEntity utxo(String txHash, int index, String address, long lovelace) {
        var entity = new AddressUtxoEntity();
        entity.setTxHash(txHash);
        entity.setOutputIndex(index);
        entity.setOwnerAddr(address);
        entity.setAmounts(List.of(Amt.builder().unit("lovelace").quantity(BigInteger.valueOf(lovelace)).build()));
        return entity;
    }

    private static TransactionInput in(String txHash, int index) {
        return TransactionInput.builder().transactionId(txHash).index(index).build();
    }

    private static Set<TransactionInput> inputs(TransactionInput... inputs) {
        return new LinkedHashSet<>(List.of(inputs));
    }

    private static TransactionOutput out(String address, long lovelace) {
        return TransactionOutput.builder()
                .address(address)
                .amounts(List.of(Amount.builder().unit("lovelace").quantity(BigInteger.valueOf(lovelace)).build()))
                .build();
    }

    private static Transaction tx(String txHash, Set<TransactionInput> inputs, TransactionOutput... outputs) {
        return Transaction.builder()
                .txHash(txHash)
                .body(TransactionBody.builder().txHash(txHash).inputs(inputs).outputs(List.of(outputs)).mint(List.of()).build())
                .build();
    }
}
