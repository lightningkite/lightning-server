@file:OptIn(com.lightningkite.lightningserver.EngineApi::class)

package com.lightningkite.lightningserver.typed.denormalize

import com.lightningkite.lightningserver.BadRequestException
import com.lightningkite.lightningserver.ForbiddenException
import com.lightningkite.lightningserver.HttpMethod
import com.lightningkite.lightningserver.NotFoundException
import com.lightningkite.lightningserver.auth.noAuth
import com.lightningkite.lightningserver.definition.GeneralServerSettings
import com.lightningkite.lightningserver.definition.builder.ServerBuilder
import com.lightningkite.lightningserver.definition.generalSettings
import com.lightningkite.lightningserver.http.*
import com.lightningkite.lightningserver.pathing.RawHttpEndpoint
import com.lightningkite.lightningserver.runtime.Execution
import com.lightningkite.lightningserver.runtime.engine
import com.lightningkite.lightningserver.runtime.handleRoot
import com.lightningkite.lightningserver.runtime.test.TestRunner
import com.lightningkite.lightningserver.runtime.test.execute
import com.lightningkite.lightningserver.runtime.test.executeStartupTasks
import com.lightningkite.lightningserver.runtime.test.testBlocking
import com.lightningkite.lightningserver.serialization.registerBasicMediaTypeCoders
import com.lightningkite.lightningserver.settings.set
import com.lightningkite.lightningserver.typed.ModelRestEndpoints
import com.lightningkite.lightningserver.typed.modelInfo
import com.lightningkite.lightningserver.typed.test
import com.lightningkite.services.data.Denormalized
import com.lightningkite.services.data.MediaType
import com.lightningkite.services.data.Queryable
import com.lightningkite.services.data.TypedData
import com.lightningkite.services.database.*
import com.lightningkite.services.database.optics.notNull
import kotlin.test.*
import kotlin.uuid.Uuid

/** Pins how denormalized fields interact with permissions. */
class DenormalizationPermissionsTest {

    object PermServer : ServerBuilder() {
        init { registerBasicMediaTypeCoders() }

        val database = setting("database", Database.Settings())

        val countryInfo = database.modelInfo<HasId<*>?, DenoCountry, Uuid>(
            auth = noAuth,
            tableName = "PermCountry",
            permissions = { ModelPermissions.allowAll() },
        )

        // Callers can do nothing with these rows.
        val secretCountryInfo = database.modelInfo<HasId<*>?, DenoCountry, Uuid>(
            auth = noAuth,
            tableName = "PermSecretCountry",
            permissions = { ModelPermissions() },
        )
        val secretCountryRest = path.path("secret-countries") include ModelRestEndpoints(secretCountryInfo)

        // Cities may only be edited while in France, and may only stay in France.
        val limitedCityInfo = database.modelInfoWithDeno<HasId<*>?, DenoCity, Uuid>(
            auth = noAuth,
            tableName = "PermLimitedCity",
            permissions = {
                ModelPermissions(
                    create = Condition.Always,
                    read = Condition.Always,
                    update = condition { it.countryName eq "France" },
                    updateRestrictions = updateRestrictions { it.countryName.mustBe { name -> name eq "France" } },
                    delete = Condition.Always,
                )
            },
        ) { city ->
            city.country.denormalizes(countryInfo) { country ->
                city.countryName watch country.name
            }
        }
        val limitedCityRest = path.path("limited-cities") include ModelRestEndpoints(limitedCityInfo)

        // Follows the old KDoc's advice: every copied field is cannotBeModified.
        val restrictedCityInfo = database.modelInfoWithDeno<HasId<*>?, DenoCity, Uuid>(
            auth = noAuth,
            tableName = "PermRestrictedCity",
            permissions = {
                ModelPermissions.allowAll<DenoCity>().withAdditionalUpdateRestrictions { city ->
                    city.countryName.cannotBeModified()
                    city.countryNameWhenAssigned.cannotBeModified()
                }
            },
        ) { city ->
            city.country.denormalizes(countryInfo) { country ->
                city.countryName watch country.name
                city.countryNameWhenAssigned snapshot country.name
            }
        }
        val restrictedCityRest = path.path("restricted-cities") include ModelRestEndpoints(restrictedCityInfo)

        // Only the reference and the name are writable; the copy has no rule.
        val whitelistedCityInfo = database.modelInfoWithDeno<HasId<*>?, DenoCity, Uuid>(
            auth = noAuth,
            tableName = "PermWhitelistedCity",
            permissions = {
                ModelPermissions.allowAll<DenoCity>().copy(
                    updateRestrictions = updateRestrictions(UpdateRestrictions.Mode.Whitelist) { city ->
                        city.country.canBeModified()
                        city.name.canBeModified()
                    }
                )
            },
        ) { city ->
            city.country.denormalizes(countryInfo) { country ->
                city.countryName watch country.name
            }
        }
        val whitelistedCityRest = path.path("whitelisted-cities") include ModelRestEndpoints(whitelistedCityInfo)

        // Only French cities may be created; nothing restricts the copied field on update.
        val frenchCityInfo = database.modelInfoWithDeno<HasId<*>?, DenoCity, Uuid>(
            auth = noAuth,
            tableName = "PermFrenchCity",
            permissions = {
                ModelPermissions(
                    create = condition { it.countryName eq "France" },
                    read = Condition.Always,
                    update = Condition.Always,
                    delete = Condition.Always,
                )
            },
        ) { city ->
            city.country.denormalizes(countryInfo) { country ->
                city.countryName watch country.name
            }
        }
        val frenchCityRest = path.path("french-cities") include ModelRestEndpoints(frenchCityInfo)

        val leakyCityInfo = database.modelInfoWithDeno<HasId<*>?, DenoCity, Uuid>(
            auth = noAuth,
            tableName = "PermLeakyCity",
            permissions = { ModelPermissions.allowAll() },
        ) { city ->
            city.country.denormalizes(secretCountryInfo) { country ->
                city.countryName watch country.name
            }
        }
        val leakyCityRest = path.path("leaky-cities") include ModelRestEndpoints(leakyCityInfo)

        val folderInfo = database.modelInfo<HasId<*>?, DenoFolder, Uuid>(
            auth = noAuth,
            tableName = "PermFolder",
            permissions = { ModelPermissions.allowAll() },
        )

        // The supported defence against referencing rows the caller shouldn't: copy the scoping field and test it.
        // "me" stands in for the caller's id.
        val noteInfo = database.modelInfoWithDeno<HasId<*>?, DenoNote, Uuid>(
            auth = noAuth,
            tableName = "PermNote",
            permissions = {
                ModelPermissions(
                    create = condition { it.folderOwner eq "me" },
                    read = condition { it.folderOwner eq "me" },
                    update = condition { it.folderOwner eq "me" },
                    updateRestrictions = updateRestrictions { it.folderOwner.mustBe { owner -> owner eq "me" } },
                    delete = condition { it.folderOwner eq "me" },
                )
            },
        ) { note ->
            note.folder.denormalizes(folderInfo) { folder ->
                note.folderOwner watch folder.owner
            }
        }
        val noteRest = path.path("notes") include ModelRestEndpoints(noteInfo)
    }

    object MisplacedCopyServer : ServerBuilder() {
        val database = setting("database", Database.Settings())

        val plainCityInfo = database.modelInfo<HasId<*>?, DenoCity, Uuid>(
            auth = noAuth,
            tableName = "PermPlainCity",
            permissions = { ModelPermissions.allowAll() },
        )

        // jobCityName sits outside job, so it would keep a caller's value while job is null.
        val employeeInfo = database.modelInfoWithDeno<HasId<*>?, DenoEmployee, Uuid>(
            auth = noAuth,
            tableName = "PermEmployee",
            permissions = { ModelPermissions.allowAll() },
        ) { employee ->
            employee.job.notNull.city.denormalizes(plainCityInfo) { city ->
                employee.jobCityName watch city.name
            }
        }
    }

    private fun permTest(debug: Boolean = false, action: suspend context(TestRunner<PermServer>) PermServer.() -> Unit) =
        PermServer.testBlocking(settings = {
            generalSettings set GeneralServerSettings(debug = debug)
            database set Database.Settings()
        }) {
            executeStartupTasks()
            action()
        }

    @Test
    fun modify_moving_the_reference_judges_limits_on_the_recalculated_copy() = permTest {
        val france = DenoCountry(name = "France")
        val spain = DenoCountry(name = "Spain")
        val paris = DenoCity(country = france._id, name = "Paris")
        execute {
            countryInfo.table().insertMany(listOf(france, spain))
            limitedCityInfo.table().insertOne(paris)
        }

        // countryName must stay "France", and moving to Spain would make it "Spain".
        assertFailsWith<NotFoundException> {
            limitedCityRest.modify.test(paris._id, null, Modification { it.country assign spain._id })
        }
        execute {
            val stored = limitedCityInfo.table().get(paris._id)!!
            assertEquals(france._id, stored.country)
            assertEquals("France", stored.countryName)
        }
    }

    @Test
    fun limits_on_a_copy_allow_a_reference_change_that_keeps_them() = permTest {
        val france = DenoCountry(name = "France")
        val alsoFrance = DenoCountry(name = "France")
        val paris = DenoCity(country = france._id, name = "Paris")
        execute {
            countryInfo.table().insertMany(listOf(france, alsoFrance))
            limitedCityInfo.table().insertOne(paris)
        }

        val moved = limitedCityRest.modify.test(paris._id, null, Modification { it.country assign alsoFrance._id })

        assertEquals(alsoFrance._id, moved.country)
        assertEquals("France", moved.countryName)
    }

    @Test
    fun replace_judges_limits_on_the_recalculated_copy_not_the_callers() = permTest {
        val france = DenoCountry(name = "France")
        val spain = DenoCountry(name = "Spain")
        val paris = DenoCity(country = france._id, name = "Paris")
        val lyon = DenoCity(country = france._id, name = "Lyon")
        execute {
            countryInfo.table().insertMany(listOf(france, spain))
            limitedCityInfo.table().insertMany(listOf(paris, lyon))
        }

        assertFailsWith<NotFoundException> {
            limitedCityRest.replace.test(paris._id, null, paris.copy(country = spain._id, countryName = "France"))
        }
        val bulkReplaced = limitedCityRest.bulkReplace.test(null, listOf(lyon.copy(country = spain._id, countryName = "France")))

        assertEquals(listOf(), bulkReplaced)
        execute {
            assertEquals(france._id, limitedCityInfo.table().get(paris._id)!!.country)
            assertEquals(france._id, limitedCityInfo.table().get(lyon._id)!!.country)
        }
    }

    @Test
    fun upsert_of_an_existing_row_judges_limits_on_the_recalculated_copy() = permTest {
        val france = DenoCountry(name = "France")
        val spain = DenoCountry(name = "Spain")
        val paris = DenoCity(country = france._id, name = "Paris")
        execute {
            countryInfo.table().insertMany(listOf(france, spain))
            limitedCityInfo.table().insertOne(paris)
        }

        // A refused update makes the upsert try an insert, which collides with the existing id.
        assertFailsWith<BadRequestException> {
            limitedCityRest.upsert.test(paris._id, null, paris.copy(country = spain._id, countryName = "France"))
        }
        execute {
            val stored = limitedCityInfo.table().get(paris._id)!!
            assertEquals(france._id, stored.country)
            assertEquals("France", stored.countryName)
        }
    }

    @Test
    fun moving_the_reference_without_assign_is_refused() = permTest {
        val france = DenoCountry(name = "France")
        val spain = DenoCountry(name = "Spain")
        val paris = DenoCity(country = france._id, name = "Paris")
        val elsewhere = DenoCity(country = france._id, name = "Elsewhere")
        execute {
            countryInfo.table().insertMany(listOf(france, spain))
            restrictedCityInfo.table().insertMany(listOf(paris, elsewhere))
        }

        // Ids are Comparable, so clamping the reference toward a target sets it to that target.
        fun moveTo(target: Uuid, from: Uuid) =
            if (target < from) Modification<DenoCity> { it.country coerceAtMost target }
            else Modification<DenoCity> { it.country coerceAtLeast target }

        assertFailsWith<BadRequestException> { restrictedCityRest.modify.test(paris._id, null, moveTo(spain._id, france._id)) }
        val nowhere = Uuid.random()
        assertFailsWith<BadRequestException> { restrictedCityRest.modify.test(elsewhere._id, null, moveTo(nowhere, france._id)) }
        // Assigning first doesn't make a later clamp acceptable.
        assertFailsWith<BadRequestException> {
            restrictedCityRest.modify.test(paris._id, null, Modification.Chain(listOf(
                Modification { it.country assign france._id },
                moveTo(spain._id, france._id),
            )))
        }

        execute {
            for (city in listOf(paris, elsewhere)) {
                val stored = restrictedCityInfo.table().get(city._id)!!
                assertEquals(france._id, stored.country)
                assertEquals("France", stored.countryName)
            }
        }
    }

    @Test
    fun copies_marked_cannotBeModified_follow_reference_changes() = permTest {
        val france = DenoCountry(name = "France")
        val spain = DenoCountry(name = "Spain")
        val paris = DenoCity(country = france._id, name = "Paris")
        execute {
            countryInfo.table().insertMany(listOf(france, spain))
            restrictedCityInfo.table().insertOne(paris)
        }

        val moved = restrictedCityRest.modify.test(paris._id, null, Modification { it.country assign spain._id })

        assertEquals("Spain", moved.countryName)
        assertEquals("Spain", moved.countryNameWhenAssigned)
    }

    @Test
    fun client_can_put_back_a_row_it_read() = permTest {
        val france = DenoCountry(name = "France")
        val spain = DenoCountry(name = "Spain")
        val paris = DenoCity(country = france._id, name = "Paris")
        execute {
            countryInfo.table().insertMany(listOf(france, spain))
            restrictedCityInfo.table().insertOne(paris)
        }

        val read = restrictedCityRest.detail.test(paris._id, null, Unit)
        val renamed = restrictedCityRest.replace.test(paris._id, null, read.copy(name = "Paname"))
        assertEquals(read.copy(name = "Paname"), renamed)

        val moved = restrictedCityRest.replace.test(paris._id, null, renamed.copy(country = spain._id, countryName = "forged"))
        assertEquals("Spain", moved.countryName)
        assertEquals("Spain", moved.countryNameWhenAssigned)
    }

    @Test
    fun whitelist_restrictions_need_no_rule_for_copies() = permTest {
        val france = DenoCountry(name = "France")
        val spain = DenoCountry(name = "Spain")
        val paris = DenoCity(country = france._id, name = "Paris")
        execute {
            countryInfo.table().insertMany(listOf(france, spain))
            whitelistedCityInfo.table().insertOne(paris)
        }

        val moved = whitelistedCityRest.modify.test(paris._id, null, Modification { it.country assign spain._id })
        assertEquals("Spain", moved.countryName)

        assertFailsWith<BadRequestException> {
            whitelistedCityRest.modify.test(paris._id, null, Modification { it.countryName assign "France" })
        }
        // The whitelist still refuses what it doesn't list.
        assertFailsWith<NotFoundException> {
            whitelistedCityRest.modify.test(paris._id, null, Modification { it._id assign Uuid.random() })
        }
    }

    @Test
    fun callers_cannot_write_a_copied_field_without_a_rule() = permTest {
        val france = DenoCountry(name = "France")
        val spain = DenoCountry(name = "Spain")
        val paris = DenoCity(country = france._id, name = "Paris")
        execute {
            countryInfo.table().insertMany(listOf(france, spain))
            frenchCityInfo.table().insertOne(paris)
        }

        frenchCityRest.modify.test(paris._id, null, Modification { it.country assign spain._id })
        assertFailsWith<BadRequestException> {
            frenchCityRest.modify.test(paris._id, null, Modification { it.countryName assign "France" })
        }

        execute {
            val stored = frenchCityInfo.table().get(paris._id)!!
            assertEquals(spain._id, stored.country)
            assertEquals("Spain", stored.countryName)
        }
    }

    @Test
    fun assigning_the_reference_and_its_copy_stores_the_recalculated_copy() = permTest {
        val france = DenoCountry(name = "France")
        val spain = DenoCountry(name = "Spain")
        val paris = DenoCity(country = france._id, name = "Paris")
        execute {
            countryInfo.table().insertMany(listOf(france, spain))
            frenchCityInfo.table().insertOne(paris)
        }

        val moved = frenchCityRest.modify.test(paris._id, null, Modification {
            it.country assign spain._id
            it.countryName assign "France"
        })

        assertEquals("Spain", moved.countryName)
    }

    @Test
    fun copied_field_shows_the_row_the_caller_references() = permTest {
        val secret = DenoCountry(name = "Codename Bluebird")
        execute { secretCountryInfo.table().insertOne(secret) }
        assertFailsWith<NotFoundException> { secretCountryRest.detail.test(secret._id, null, Unit) }

        // Intended: the caller chooses the reference, and nothing in leakyCityInfo's rules restricts it (see
        // a_copied_scope_refuses_every_write_to_a_row_the_caller_must_not_reference for how to).
        val probe = leakyCityRest.insert.test(null, DenoCity(country = secret._id, name = "Probe"))
        assertEquals("Codename Bluebird", probe.countryName)

        execute { secretCountryInfo.table().updateOneById(secret._id, Modification { it.name assign "Codename Kestrel" }) }
        assertEquals("Codename Kestrel", leakyCityRest.detail.test(probe._id, null, Unit).countryName)

        val missing = Uuid.random()
        val error = assertFailsWith<BadRequestException> {
            leakyCityRest.insert.test(null, DenoCity(country = missing, name = "Probe"))
        }
        assertEquals("DenoCountry $missing not recognized", error.message)
    }

    @Test
    fun a_copied_scope_refuses_every_write_to_a_row_the_caller_must_not_reference() = permTest {
        val mine = DenoFolder(owner = "me")
        val alsoMine = DenoFolder(owner = "me")
        val theirs = DenoFolder(owner = "them")
        val note = DenoNote(folder = mine._id, text = "mine")
        execute {
            folderInfo.table().insertMany(listOf(mine, alsoMine, theirs))
            noteInfo.table().insertOne(note)
        }

        assertFailsWith<ForbiddenException> {
            noteRest.insert.test(null, DenoNote(folder = theirs._id, folderOwner = "me"))
        }
        val bulk = noteRest.insertBulk.test(null, listOf(
            DenoNote(folder = alsoMine._id, text = "bulk mine"),
            DenoNote(folder = theirs._id, folderOwner = "me", text = "bulk theirs"),
        ))
        assertEquals(listOf("bulk mine"), bulk.map { it.text })
        assertFailsWith<ForbiddenException> {
            noteRest.upsert.test(Uuid.random(), null, DenoNote(folder = theirs._id, folderOwner = "me"))
        }
        assertFailsWith<ForbiddenException> {
            noteRest.upsert.test(note._id, null, note.copy(folder = theirs._id))
        }
        assertFailsWith<NotFoundException> {
            noteRest.replace.test(note._id, null, note.copy(folder = theirs._id))
        }
        assertEquals(listOf(), noteRest.bulkReplace.test(null, listOf(note.copy(folder = theirs._id))))
        assertFailsWith<NotFoundException> {
            noteRest.modify.test(note._id, null, Modification { it.folder assign theirs._id })
        }
        execute {
            assertEquals(mine._id, noteInfo.table().get(note._id)!!.folder)
            assertEquals(0, noteInfo.table().count(condition { it.folder eq theirs._id }))
        }

        assertEquals(alsoMine._id, noteRest.modify.test(note._id, null, Modification { it.folder assign alsoMine._id }).folder)
        assertEquals(mine._id, noteRest.replace.test(note._id, null, note).folder)
        assertEquals("upserted", noteRest.upsert.test(note._id, null, note.copy(text = "upserted")).text)
        assertEquals("me", noteRest.insert.test(null, DenoNote(folder = alsoMine._id, folderOwner = "them")).folderOwner)
    }

    @Test
    fun copy_outside_its_references_nullable_parent_fails_when_built() {
        // The copy would keep a caller's value while job is null and nothing is copied.
        val error = assertFailsWith<IllegalArgumentException> { MisplacedCopyServer.employeeInfo.denormalizations }
        assertContains(error.message!!, "must be inside job")
    }

    @Test
    fun bulk_insert_judges_the_copied_value_not_the_callers() = permTest {
        val france = DenoCountry(name = "France")
        val spain = DenoCountry(name = "Spain")
        execute { countryInfo.table().insertMany(listOf(france, spain)) }

        val inserted = frenchCityRest.insertBulk.test(null, listOf(
            DenoCity(country = france._id, name = "Paris"),
            DenoCity(country = spain._id, name = "Madrid", countryName = "France"),
        ))

        assertEquals(listOf("Paris"), inserted.map { it.name })
        execute { assertEquals(1, frenchCityInfo.table().count()) }
    }

    context(_: TestRunner<PermServer>)
    private suspend fun upsertSpanishCityOverHttp(json: String, id: Uuid) = engine.handleRoot(
        HttpRequest(
            path = RawHttpEndpoint(asString = "/french-cities/$id", method = HttpMethod.POST),
            queryParameters = QueryParameters.EMPTY,
            headers = HttpHeaders.EMPTY,
            domain = "example.com",
            protocol = "https",
            sourceIp = "local",
            body = TypedData.text(json, MediaType.Application.Json),
        ),
        Execution.ID.generate(),
    )

    @Test
    fun refused_upsert_is_forbidden() = permTest {
        val spain = DenoCountry(name = "Spain")
        execute { countryInfo.table().insertOne(spain) }
        val madrid = DenoCity(country = spain._id, name = "Madrid")
        val json = engine.externalSerialization.json.encodeToString(DenoCity.serializer(), madrid)

        val response = upsertSpanishCityOverHttp(json, madrid._id)

        assertEquals(HttpStatus.Forbidden, response.status)
        assertFalse(response.body!!.text().contains("France"))
    }

    @Test
    fun refused_upsert_hides_the_create_rule_in_debug_mode() = permTest(debug = true) {
        val spain = DenoCountry(name = "Spain")
        execute { countryInfo.table().insertOne(spain) }
        val madrid = DenoCity(country = spain._id, name = "Madrid")
        val json = engine.externalSerialization.json.encodeToString(DenoCity.serializer(), madrid)

        val response = upsertSpanishCityOverHttp(json, madrid._id)

        // Debug mode is for development, but the rule can name ids.
        assertEquals(HttpStatus.Forbidden, response.status)
        assertFalse(response.body!!.text().contains("France"))
    }
}

@Queryable
data class DenoEmployee(
    override val _id: Uuid = Uuid.random(),
    val job: DenoJob? = null,
    @Denormalized val jobCityName: String = "",
) : HasId<Uuid>

@Queryable
data class DenoFolder(
    override val _id: Uuid = Uuid.random(),
    val owner: String,
) : HasId<Uuid>

@Queryable
data class DenoNote(
    override val _id: Uuid = Uuid.random(),
    val folder: Uuid,
    @Denormalized val folderOwner: String = "",
    val text: String = "",
) : HasId<Uuid>
