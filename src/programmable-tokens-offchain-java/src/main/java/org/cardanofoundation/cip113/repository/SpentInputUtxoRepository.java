package org.cardanofoundation.cip113.repository;

import com.bloxbean.cardano.yaci.store.utxo.storage.impl.model.AddressUtxoEntity;
import com.bloxbean.cardano.yaci.store.utxo.storage.impl.model.UtxoId;
import org.springframework.data.jpa.repository.Query;
import org.springframework.data.repository.Repository;
import org.springframework.data.repository.query.Param;

import java.util.Collection;
import java.util.List;

/**
 * Resolves the UTxOs a block's transactions spend, in ONE query.
 *
 * <p>{@code BalanceEventListener} sees every transaction on chain and needs the address and
 * value behind each input. {@code UtxoRepository.findAllById} does not help: {@code UtxoId} is a
 * composite key, and Spring Data's {@code SimpleJpaRepository} answers a composite-key
 * {@code findAllById} by calling {@code findById} once per id — the same round trip per input it
 * was meant to replace.
 *
 * <p>⛔ <b>Both columns are bound, and the output index is not optional.</b> yaci-store declares
 * {@code address_utxo}'s primary key as {@code (output_index, tx_hash)} — output index FIRST — and
 * has no index on {@code tx_hash} alone. Filtering on {@code tx_hash IN (...)} by itself is
 * therefore a sequential scan of the whole UTxO table on PostgreSQL 15, which has no skip scan:
 * measured 2026-12-07 on yaci-store 0.1.6's DDL with 4.5M rows, ~280 ms per block, against
 * ~11 ms with {@code output_index IN (...)} added, which turns it into a primary-key index scan.
 * The caller matches exact {@code txHash#index} pairs afterwards.
 */
public interface SpentInputUtxoRepository extends Repository<AddressUtxoEntity, UtxoId> {

    @Query("SELECT a FROM AddressUtxoEntity a WHERE a.outputIndex IN :outputIndexes AND a.txHash IN :txHashes")
    List<AddressUtxoEntity> findByOutputIndexInAndTxHashIn(
            @Param("outputIndexes") Collection<Integer> outputIndexes,
            @Param("txHashes") Collection<String> txHashes);
}
