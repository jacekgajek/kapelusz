package com.jacekgajek.kapelusz.app.sync

import com.jacekgajek.kapelusz.app.bands.BandRepository
import com.jacekgajek.kapelusz.app.storage.InMemoryStore
import com.jacekgajek.kapelusz.app.testing.FakeServer
import com.jacekgajek.kapelusz.ops.AddMember
import io.kotest.assertions.withClue
import io.kotest.core.spec.style.ExpectSpec
import io.kotest.engine.coroutines.coroutineTestScope
import io.kotest.matchers.shouldBe

/** [SyncEngine.sendNow]: a screen sends a band's changes before a call that needs the server to know them. */
class SendNowTest :
    ExpectSpec({
        coroutineTestScope = true

        expect("it sends a band's unsent changes and asks nothing when there are none") {
            val server = FakeServer()
            var nextId = 0
            val repository = BandRepository(InMemoryStore(), coroutineTestScope, { "id${nextId++}" })
            val sync = SyncEngine(ApiClient(server.client, "https://api.test") { "alice:0" }, repository, coroutineTestScope)
            repository.load("alice")
            repository.createBand("Night Owls", "PLN", "Alice")
            repository.dispatch(AddMember("bob", "Bob"))
            val bandId = repository.currentBandId!!

            sync.sendNow(bandId)
            withClue("the server has the band and the member when the call returns") {
                server.bands.getValue(bandId).members.map { it.name } shouldBe listOf("Alice", "Bob")
            }

            val requests = server.requests
            sync.sendNow(bandId)
            withClue("nothing waits: no request") { server.requests shouldBe requests }
        }
    })
