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
 * was meant to replace. Selecting by {@code tx_hash} alone uses the leading column of
 * {@code address_utxo}'s primary key; the caller matches the output index.
 */
public interface SpentInputUtxoRepository extends Repository<AddressUtxoEntity, UtxoId> {

    @Query("SELECT a FROM AddressUtxoEntity a WHERE a.txHash IN :txHashes")
    List<AddressUtxoEntity> findByTxHashIn(@Param("txHashes") Collection<String> txHashes);
}
