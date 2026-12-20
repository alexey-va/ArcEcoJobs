package ru.ruscrafting.ecojobs.integration

import dev.unnm3d.rediseconomy.api.RedisEconomyAPI
import dev.unnm3d.rediseconomy.currency.Currency
import io.kotest.core.spec.style.StringSpec
import io.kotest.matchers.shouldBe
import io.mockk.Called
import io.mockk.every
import io.mockk.mockk
import io.mockk.verify
import io.mockk.verifySequence
import net.milkbowl.vault.economy.EconomyResponse
import org.bukkit.Bukkit
import org.mockbukkit.mockbukkit.entity.PlayerMock
import ru.arc.paper.testing.MockBukkitTestRuntime
import ru.ruscrafting.ecojobs.config.ShopCurrency
import ru.ruscrafting.ecojobs.shop.PaymentOutcome
import java.math.BigDecimal

class RedisTokenShopPaymentGatewayTest : StringSpec({
    val price = BigDecimal("90")
    lateinit var paper: MockBukkitTestRuntime
    lateinit var buyer: PlayerMock
    lateinit var api: RedisEconomyAPI
    lateinit var tokens: Currency
    lateinit var vault: Currency

    beforeTest {
        paper = MockBukkitTestRuntime.open()
        buyer = paper.addPlayer("NamedBuyerQA")
        api = mockk()
        tokens = mockk()
        vault = mockk()
        every { api.getCurrencyByName("tokens") } returns tokens
        every { api.getCurrencyByName("vault") } returns vault
        every { tokens.currencyName } returns "tokens"
        every { tokens.transactionTax } returns 0.0
    }
    afterTest { paper.close() }

    "routes only TOKENS to the named Redis currency" {
        val gateway = RedisTokenShopPaymentGateway { api }

        gateway.forCurrency(ShopCurrency.TOKENS) shouldBe gateway
        gateway.forCurrency(ShopCurrency.MONEY) shouldBe null
        every { tokens.getBalance(buyer.uniqueId) } returns 100.0
        gateway.has(buyer.uniqueId, price) shouldBe true
        verify { vault wasNot Called }
    }

    "withdraws from each buyer's token wallet using that buyer's live name" {
        val other = paper.addPlayer("OtherBuyerQA")
        every { tokens.getBalance(buyer.uniqueId) } returnsMany listOf(100.0, 10.0)
        every { tokens.getBalance(other.uniqueId) } returnsMany listOf(130.0, 40.0)
        every { tokens.withdrawPlayer(buyer.uniqueId, any(), 90.0, "arc-ecojobs-shop") } returns success(90.0, 10.0)
        every { tokens.withdrawPlayer(other.uniqueId, any(), 90.0, "arc-ecojobs-shop") } returns success(90.0, 40.0)
        val gateway = RedisTokenShopPaymentGateway { api }

        gateway.charge(buyer.uniqueId, price) shouldBe PaymentOutcome.ACCEPTED
        gateway.charge(other.uniqueId, price) shouldBe PaymentOutcome.ACCEPTED
        verify(exactly = 1) { tokens.withdrawPlayer(buyer.uniqueId, buyer.name, 90.0, "arc-ecojobs-shop") }
        verify(exactly = 1) { tokens.withdrawPlayer(other.uniqueId, other.name, 90.0, "arc-ecojobs-shop") }
        verify(exactly = 2) { tokens.withdrawPlayer(any(), any(), any(), any()) }
        verify(exactly = 0) { api.getCurrencyByName("vault") }
        verify { vault wasNot Called }
    }

    "reports insufficient named-token balance without charging" {
        every { tokens.getBalance(buyer.uniqueId) } returns 80.0
        val gateway = RedisTokenShopPaymentGateway { api }

        gateway.has(buyer.uniqueId, price) shouldBe false
        gateway.charge(buyer.uniqueId, price) shouldBe PaymentOutcome.REJECTED
        verify(exactly = 0) { tokens.withdrawPlayer(any(), any(), any(), any()) }
    }

    "rejects provider refusal and never falls back to vault" {
        every { tokens.getBalance(buyer.uniqueId) } returns 100.0
        every { tokens.withdrawPlayer(buyer.uniqueId, any(), 90.0, "arc-ecojobs-shop") } returns failure(90.0, 100.0)
        val gateway = RedisTokenShopPaymentGateway { api }

        gateway.charge(buyer.uniqueId, price) shouldBe PaymentOutcome.REJECTED
        verifySequence {
            api.getCurrencyByName("tokens")
            tokens.getBalance(buyer.uniqueId)
            tokens.transactionTax
            tokens.withdrawPlayer(buyer.uniqueId, buyer.name, 90.0, "arc-ecojobs-shop")
        }
        verify { vault wasNot Called }
    }

    "rejects a disconnected buyer before asking the provider" {
        val other = paper.addPlayer("StillOnlineQA")
        val buyerId = buyer.uniqueId
        every { tokens.getBalance(buyerId) } returnsMany listOf(100.0, 10.0)
        every { tokens.withdrawPlayer(buyerId, any(), 90.0, "arc-ecojobs-shop") } returns success(90.0, 10.0)
        var providerCalls = 0
        val gateway = RedisTokenShopPaymentGateway {
            providerCalls++
            api
        }

        buyer.disconnect() shouldBe true
        Bukkit.getPlayer(buyerId) shouldBe null
        Bukkit.getPlayer(other.uniqueId) shouldBe other
        gateway.charge(buyerId, price) shouldBe PaymentOutcome.REJECTED
        providerCalls shouldBe 0
        verify { listOf(api, tokens, vault) wasNot Called }
    }

    "keeps provider or named-currency absence unknown" {
        val noApi = RedisTokenShopPaymentGateway { null }
        noApi.charge(buyer.uniqueId, price) shouldBe PaymentOutcome.UNKNOWN
        noApi.has(buyer.uniqueId, price) shouldBe false

        every { api.getCurrencyByName("tokens") } returns null
        val noTokens = RedisTokenShopPaymentGateway { api }
        noTokens.charge(buyer.uniqueId, price) shouldBe PaymentOutcome.UNKNOWN
    }

    "reports an unconfirmed charge without a second mutation or fallback" {
        every { tokens.getBalance(buyer.uniqueId) } returnsMany listOf(100.0, 100.0)
        every { tokens.withdrawPlayer(buyer.uniqueId, any(), 90.0, "arc-ecojobs-shop") } returns success(90.0, 10.0)
        val gateway = RedisTokenShopPaymentGateway { api }

        gateway.charge(buyer.uniqueId, price) shouldBe PaymentOutcome.UNKNOWN
        verifySequence {
            api.getCurrencyByName("tokens")
            tokens.getBalance(buyer.uniqueId)
            tokens.transactionTax
            tokens.withdrawPlayer(buyer.uniqueId, buyer.name, 90.0, "arc-ecojobs-shop")
            tokens.getBalance(buyer.uniqueId)
        }
        verify { vault wasNot Called }
    }
})

private fun success(amount: Double, balance: Double) = EconomyResponse(amount, balance, EconomyResponse.ResponseType.SUCCESS, null)
private fun failure(amount: Double, balance: Double) = EconomyResponse(amount, balance, EconomyResponse.ResponseType.FAILURE, "rejected")
