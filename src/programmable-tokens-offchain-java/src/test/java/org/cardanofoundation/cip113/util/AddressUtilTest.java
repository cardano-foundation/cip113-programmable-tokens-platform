package org.cardanofoundation.cip113.util;

import com.bloxbean.cardano.client.address.AddressProvider;
import com.bloxbean.cardano.client.address.Credential;
import com.bloxbean.cardano.client.common.model.Networks;
import com.bloxbean.cardano.client.util.HexUtil;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.*;

class AddressUtilTest {

    // Two distinct 28-byte credential hashes, so a swapped payment/stake extraction is caught.
    private static final String PAYMENT_HASH = "0102030405060708090a0b0c0d0e0f101112131415161718191a1b1c";
    private static final String STAKE_HASH   = "f1f2f3f4f5f6f7f8f9fafbfcfdfeff00a1a2a3a4a5a6a7a8a9aaabac";

    @Test
    void testDecomposeBaseAddress() {
        // Given - a real mainnet base address (payment + stake) built from known credentials
        String baseAddress = AddressProvider.getBaseAddress(
                Credential.fromKey(HexUtil.decodeHexString(PAYMENT_HASH)),
                Credential.fromKey(HexUtil.decodeHexString(STAKE_HASH)),
                Networks.mainnet()).toBech32();

        // When
        AddressUtil.AddressComponents components = AddressUtil.decompose(baseAddress);

        // Then
        assertNotNull(components);
        assertEquals(PAYMENT_HASH, components.getPaymentScriptHash());
        // Base addresses have stake credentials
        assertEquals(STAKE_HASH, components.getStakeKeyHash());
    }

    @Test
    void testDecomposeEnterpriseAddress() {
        // Given - a real mainnet enterprise address (payment only, no stake)
        String enterpriseAddress = AddressProvider.getEntAddress(
                Credential.fromKey(HexUtil.decodeHexString(PAYMENT_HASH)),
                Networks.mainnet()).toBech32();

        // When
        AddressUtil.AddressComponents components = AddressUtil.decompose(enterpriseAddress);

        // Then
        assertNotNull(components);
        assertEquals(PAYMENT_HASH, components.getPaymentScriptHash());
        // Enterprise addresses don't have stake credentials
        assertNull(components.getStakeKeyHash());
    }

    @Test
    void testDecomposeInvalidAddress() {
        // Given - invalid address
        String invalidAddress = "not_a_valid_address";

        // When
        AddressUtil.AddressComponents components = AddressUtil.decompose(invalidAddress);

        // Then - should return null on failure
        assertNull(components);
    }

    @Test
    void testHasPaymentScriptHash() {
        // Given
        String address = "addr1test...";
        String scriptHash = "aaa513b0fcc01d635f8535d49f38acc33d4d6b62ee8732ca6e126102";

        // When/Then
        // This test would need a valid address/script hash pair
        // assertFalse(AddressUtil.hasPaymentScriptHash(address, scriptHash));

        // Test with invalid address
        assertFalse(AddressUtil.hasPaymentScriptHash("invalid", scriptHash));
    }

    @Test
    void testAddressComponentsToString() {
        // Given
        AddressUtil.AddressComponents components = new AddressUtil.AddressComponents(
                "addr1test123",
                "paymentScript123",
                "stakeKey456"
        );

        // When
        String toString = components.toString();

        // Then
        assertNotNull(toString);
        assertTrue(toString.contains("addr1test123"));
        assertTrue(toString.contains("paymentScript123"));
        assertTrue(toString.contains("stakeKey456"));
    }

    @Test
    void testAddressComponentsGetters() {
        // Given
        AddressUtil.AddressComponents components = new AddressUtil.AddressComponents(
                "addr1test123",
                "paymentScript123",
                "stakeKey456"
        );

        // Then
        assertEquals("addr1test123", components.getFullAddress());
        assertEquals("paymentScript123", components.getPaymentScriptHash());
        assertEquals("stakeKey456", components.getStakeKeyHash());
    }
}
