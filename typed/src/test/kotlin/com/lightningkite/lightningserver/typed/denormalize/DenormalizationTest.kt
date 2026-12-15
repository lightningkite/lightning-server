package com.lightningkite.lightningserver.typed.denormalize

import com.lightningkite.lightningserver.BadRequestException
import com.lightningkite.lightningserver.ForbiddenException
import com.lightningkite.lightningserver.NotFoundException
import com.lightningkite.lightningserver.auth.noAuth
import com.lightningkite.lightningserver.definition.GeneralServerSettings
import com.lightningkite.lightningserver.definition.builder.ServerBuilder
import com.lightningkite.lightningserver.definition.generalSettings
import com.lightningkite.lightningserver.runtime.test.TestRunner
import com.lightningkite.lightningserver.runtime.test.execute
import com.lightningkite.lightningserver.runtime.test.executeStartupTasks
import com.lightningkite.lightningserver.runtime.test.testBlocking
import com.lightningkite.lightningserver.serialization.registerBasicMediaTypeCoders
import com.lightningkite.lightningserver.settings.set
import com.lightningkite.lightningserver.settings.setStatic
import com.lightningkite.lightningserver.typed.ModelRestEndpoints
import com.lightningkite.lightningserver.typed.denormalize.denormalizes
import com.lightningkite.lightningserver.typed.modelInfo
import com.lightningkite.lightningserver.typed.test
import com.lightningkite.services.data.Denormalized
import com.lightningkite.services.data.Queryable
import com.lightningkite.services.database.*
import com.lightningkite.services.database.optics.notNull
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.toList
import java.util.concurrent.atomic.AtomicInteger
import kotlin.test.*
import kotlin.uuid.Uuid

class DenormalizationTest {

    object DenoServer : ServerBuilder() {
        init { registerBasicMediaTypeCoders() }

        val database = setting("database", Database.Settings())

        val countryInfo = database.modelInfo<HasId<*>?, DenoCountry, Uuid>(
            auth = noAuth,
            tableName = "DenoCountry",
            permissions = { ModelPermissions.allowAll() },
        )

        val cityInfo = database.modelInfoWithDeno<HasId<*>?, DenoCity, Uuid>(
            auth = noAuth,
            tableName = "DenoCity",
            permissions = { ModelPermissions.allowAll() },
        ) { city ->
            city.country.denormalizes(countryInfo) { country ->
                city.countryName watch country.name
                city.countryNameWhenAssigned snapshot country.name
            }
        }

        val personInfo = database.modelInfoWithDeno<HasId<*>?, DenoPerson, Uuid>(
            auth = noAuth,
            tableName = "DenoPerson",
            permissions = {
                ModelPermissions.allowAll<DenoPerson>().withAdditionalUpdateRestrictions { person ->
                    person.country.cannotBeModified()
                    person.countryName.cannotBeModified()
                    person.favoriteCityName.cannotBeModified()
                }
            },
        ) { person ->
            person.city.denormalizes(cityInfo) { city ->
                person.country watch city.country
            }
            person.country.denormalizes(countryInfo) { country ->
                person.countryName watch country.name
            }
            person.favoriteCity.denormalizes(cityInfo) { city ->
                person.favoriteCityName watch city.name
            }
            person.job.notNull.city.denormalizes(cityInfo) { city ->
                person.job.notNull.cityName watch city.name
            }
        }

        val frenchCityInfo = database.modelInfoWithDeno<HasId<*>?, DenoCity, Uuid>(
            auth = noAuth,
            tableName = "DenoFrenchCity",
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

        val shoutingCityInfo = database.modelInfoWithDeno<HasId<*>?, DenoCity, Uuid>(
            auth = noAuth,
            tableName = "DenoShoutingCity",
            permissions = { ModelPermissions.allowAll() },
        ) { city ->
            city.country.denormalizes(countryInfo) { country ->
                city.countryName.watch(country.name) { it.name.uppercase() }
            }
        }
        val shoutingCityRest = path.path("shouting-cities") include ModelRestEndpoints(shoutingCityInfo)

        val countryReads = AtomicInteger()
        val countedCountryInfo = database.modelInfo<HasId<*>?, DenoCountry, Uuid>(
            auth = noAuth,
            tableName = "DenoCountedCountry",
            permissions = { ModelPermissions.allowAll() },
            signals = { table ->
                object : Table<DenoCountry> by table {
                    override suspend fun find(
                        condition: Condition<DenoCountry>,
                        orderBy: List<SortPart<DenoCountry>>,
                        skip: Int,
                        limit: Int,
                        maxQueryMs: Long,
                    ): Flow<DenoCountry> {
                        countryReads.incrementAndGet()
                        return table.find(condition, orderBy, skip, limit, maxQueryMs)
                    }
                }
            },
        )
        val countedCityInfo = database.modelInfoWithDeno<HasId<*>?, DenoCity, Uuid>(
            auth = noAuth,
            tableName = "DenoCountedCity",
            permissions = { ModelPermissions.allowAll() },
        ) { city ->
            city.country.denormalizes(countedCountryInfo) { country ->
                city.countryName watch country.name
                city.countryNameWhenAssigned snapshot country.name
            }
        }
        val countedCityRest = path.path("counted-cities") include ModelRestEndpoints(countedCityInfo)

        val atlantis = DenoCountry(name = "Atlantis")
        // A hook below the denormalizing layer that moves every new city to Atlantis.
        val movedByHookCityInfo = database.modelInfoWithDeno<HasId<*>?, DenoCity, Uuid>(
            auth = noAuth,
            tableName = "DenoMovedByHookCity",
            permissions = { ModelPermissions.allowAll() },
            postPermissionsForUser = { table -> table.interceptCreate { it.copy(country = atlantis._id) } },
        ) { city ->
            city.country.denormalizes(countryInfo) { country ->
                city.countryName watch country.name
            }
        }
        val movedByHookCityRest = path.path("moved-by-hook-cities") include ModelRestEndpoints(movedByHookCityInfo)

        val cityRefresh = path.path("city-deno") include DenormalizationRefreshEndpoints(cityInfo)
        val personRefresh = path.path("person-deno") include DenormalizationRefreshEndpoints(personInfo)
        val personRest = path.path("people") include ModelRestEndpoints(personInfo)
    }

    object MisconfiguredServer : ServerBuilder() {
        val database = setting("database", Database.Settings())

        val readsACopy = database.modelInfoWithDeno<HasId<*>?, DenoPerson, Uuid>(
            auth = noAuth,
            tableName = "ReadsACopyPerson",
            permissions = { ModelPermissions.allowAll() },
        ) { person ->
            person.city.denormalizes(DenoServer.cityInfo) { city ->
                person.countryName watch city.countryName
            }
        }

        val writesAnUnmarkedField = database.modelInfoWithDeno<HasId<*>?, DenoCity, Uuid>(
            auth = noAuth,
            tableName = "UnmarkedCity",
            permissions = { ModelPermissions.allowAll() },
        ) { city ->
            city.country.denormalizes(DenoServer.countryInfo) { country ->
                city.name watch country.name
            }
        }

        val copiesOutsideTheNullableParent = database.modelInfoWithDeno<HasId<*>?, DenoPerson, Uuid>(
            auth = noAuth,
            tableName = "OutsideParentPerson",
            permissions = { ModelPermissions.allowAll() },
        ) { person ->
            person.job.notNull.city.denormalizes(DenoServer.cityInfo) { city ->
                person.countryName.snapshot { it.name }
            }
        }
    }

    private fun denoTest(action: suspend context(TestRunner<DenoServer>) DenoServer.() -> Unit) =
        DenoServer.testBlocking(settings = {
            generalSettings set GeneralServerSettings()
            database set Database.Settings()
        }) {
            executeStartupTasks()
            action()
        }

    @Test
    fun create_copies_referenced_fields() = denoTest {
        val france = DenoCountry(name = "France")
        val paris = DenoCity(country = france._id, name = "Paris")
        val person = DenoPerson(city = paris._id)
        execute {
            countryInfo.table().insertOne(france)
            cityInfo.table().insertOne(paris)
            personInfo.table().insertOne(person)
        }

        execute {
            val storedCity = cityInfo.table().get(paris._id)!!
            assertEquals("France", storedCity.countryName)
            assertEquals("France", storedCity.countryNameWhenAssigned)
            assertEquals("France", personInfo.table().get(person._id)!!.countryName)
        }
    }

    @Test
    fun watch_follows_the_referenced_model_and_snapshot_does_not() = denoTest {
        val france = DenoCountry(name = "France")
        val paris = DenoCity(country = france._id, name = "Paris")
        execute {
            countryInfo.table().insertOne(france)
            cityInfo.table().insertOne(paris)
            countryInfo.table().updateOneById(france._id, Modification { it.name assign "République française" })
        }

        execute {
            val storedCity = cityInfo.table().get(paris._id)!!
            assertEquals("République française", storedCity.countryName)
            assertEquals("France", storedCity.countryNameWhenAssigned)
        }
    }

    @Test
    fun reference_under_a_nullable_parent_is_followed_when_present() = denoTest {
        val france = DenoCountry(name = "France")
        val paris = DenoCity(country = france._id, name = "Paris")
        val lyon = DenoCity(country = france._id, name = "Lyon")
        val unemployed = DenoPerson(city = paris._id)
        val employed = DenoPerson(city = paris._id, job = DenoJob(city = paris._id))
        execute {
            countryInfo.table().insertOne(france)
            cityInfo.table().insert(listOf(paris, lyon))
            personInfo.table().insert(listOf(unemployed, employed))
        }

        execute {
            assertEquals(null, personInfo.table().get(unemployed._id)!!.job)
            assertEquals("Paris", personInfo.table().get(employed._id)!!.job?.cityName)

            personInfo.table().updateOneById(unemployed._id, Modification { it.job assign DenoJob(city = lyon._id) })
            assertEquals("Lyon", personInfo.table().get(unemployed._id)!!.job?.cityName)

            cityInfo.table().updateOneById(paris._id, Modification { it.name assign "Paname" })
            assertEquals("Paname", personInfo.table().get(employed._id)!!.job?.cityName)
        }
    }

    /** Person.countryName comes from Country.name through Person.country, which is denormalized from City.country. */
    @Test
    fun stored_intermediate_reference_follows_the_source() = denoTest {
        val france = DenoCountry(name = "France")
        val paris = DenoCity(country = france._id, name = "Paris")
        val person = DenoPerson(city = paris._id)
        execute {
            countryInfo.table().insertOne(france)
            cityInfo.table().insertOne(paris)
            personInfo.table().insertOne(person)
            countryInfo.table().updateOneById(france._id, Modification { it.name assign "République française" })
        }

        execute {
            assertEquals("République française", personInfo.table().get(person._id)!!.countryName)
        }
    }

    @Test
    fun moving_the_intermediate_reference_recalculates_downstream_fields() = denoTest {
        val france = DenoCountry(name = "France")
        val spain = DenoCountry(name = "Spain")
        val border = DenoCity(country = france._id, name = "Hendaye")
        val person = DenoPerson(city = border._id)
        execute {
            countryInfo.table().insertMany(listOf(france, spain))
            cityInfo.table().insertOne(border)
            personInfo.table().insertOne(person)
            cityInfo.table().updateOneById(border._id, Modification { it.country assign spain._id })
        }

        execute {
            val stored = personInfo.table().get(person._id)!!
            assertEquals(spain._id, stored.country)
            assertEquals("Spain", stored.countryName)
        }
    }

    @Test
    fun client_reference_change_updates_restricted_denormalized_fields() = denoTest {
        val france = DenoCountry(name = "France")
        val spain = DenoCountry(name = "Spain")
        val paris = DenoCity(country = france._id, name = "Paris")
        val madrid = DenoCity(country = spain._id, name = "Madrid")
        val person = DenoPerson(city = paris._id)
        execute {
            countryInfo.table().insertMany(listOf(france, spain))
            cityInfo.table().insertMany(listOf(paris, madrid))
            personInfo.table().insertOne(person)
        }

        val updated = personRest.modify.test(person._id, null, Modification { it.city assign madrid._id })

        assertEquals("Spain", updated.countryName)
    }

    @Test
    fun clients_cannot_write_restricted_denormalized_fields() = denoTest {
        val france = DenoCountry(name = "France")
        val paris = DenoCity(country = france._id, name = "Paris")
        val person = DenoPerson(city = paris._id)
        execute {
            countryInfo.table().insertOne(france)
            cityInfo.table().insertOne(paris)
            personInfo.table().insertOne(person)
        }

        assertFailsWith<BadRequestException> {
            personRest.modify.test(person._id, null, Modification { it.countryName assign "forged" })
        }
        execute { assertEquals("France", personInfo.table().get(person._id)!!.countryName) }
    }

    @Test
    fun assigning_a_parent_recalculates_the_copies_inside_it() = denoTest {
        val france = DenoCountry(name = "France")
        val paris = DenoCity(country = france._id, name = "Paris")
        val lyon = DenoCity(country = france._id, name = "Lyon")
        val person = DenoPerson(city = paris._id, job = DenoJob(city = paris._id))
        execute {
            countryInfo.table().insertOne(france)
            cityInfo.table().insertMany(listOf(paris, lyon))
            personInfo.table().insertOne(person)
        }

        val moved = personRest.modify.test(person._id, null, Modification { it.job assign DenoJob(city = lyon._id, cityName = "forged") })
        assertEquals("Lyon", moved.job?.cityName)

        val unemployed = personRest.modify.test(person._id, null, Modification { it.job assign null })
        assertNull(unemployed.job)
    }

    @Test
    fun nested_reference_changed_without_assign_is_refused() = denoTest {
        val france = DenoCountry(name = "France")
        val paris = DenoCity(country = france._id, name = "Paris")
        val lyon = DenoCity(country = france._id, name = "Lyon")
        val person = DenoPerson(city = paris._id, job = DenoJob(city = paris._id))
        execute {
            countryInfo.table().insertOne(france)
            cityInfo.table().insertMany(listOf(paris, lyon))
            personInfo.table().insertOne(person)
        }

        // Ids are Comparable, so clamping the reference toward a target sets it to that target.
        val toLyon = if (lyon._id < paris._id) Modification<DenoPerson> { it.job.notNull.city coerceAtMost lyon._id }
        else Modification<DenoPerson> { it.job.notNull.city coerceAtLeast lyon._id }
        assertFailsWith<BadRequestException> { personRest.modify.test(person._id, null, toLyon) }

        execute { assertEquals(DenoJob(city = paris._id, cityName = "Paris"), personInfo.table().get(person._id)!!.job) }
    }

    @Test
    fun callers_copy_under_an_unset_optional_reference_is_cleared() = denoTest {
        val france = DenoCountry(name = "France")
        val paris = DenoCity(country = france._id, name = "Paris")
        execute {
            countryInfo.table().insertOne(france)
            cityInfo.table().insertOne(paris)
        }

        val inserted = personRest.insert.test(null, DenoPerson(city = paris._id, favoriteCityName = "forged"))

        assertNull(inserted.favoriteCityName)
        execute { assertNull(personInfo.table().get(inserted._id)!!.favoriteCityName) }
    }

    @Test
    fun create_permission_judges_the_copied_value_not_the_callers() = denoTest {
        val france = DenoCountry(name = "France")
        val spain = DenoCountry(name = "Spain")
        execute { countryInfo.table().insertMany(listOf(france, spain)) }

        assertFailsWith<ForbiddenException> {
            frenchCityRest.insert.test(null, DenoCity(country = spain._id, name = "Madrid", countryName = "France"))
        }
        assertFailsWith<ForbiddenException> {
            frenchCityRest.upsert.test(Uuid.random(), null, DenoCity(country = spain._id, name = "Madrid", countryName = "France"))
        }
        execute { assertEquals(0, frenchCityInfo.table().count()) }

        val paris = frenchCityRest.insert.test(null, DenoCity(country = france._id, name = "Paris", countryName = "Spain"))
        assertEquals("France", paris.countryName)
    }

    @Test
    fun reading_a_denormalized_field_fails_when_built() {
        val error = assertFailsWith<IllegalArgumentException> { MisconfiguredServer.readsACopy.denormalizations }
        assertContains(error.message!!, "'countryName' is itself @Denormalized")
    }

    @Test
    fun reading_a_denormalized_field_fails_when_run() {
        val error = assertFailsWith<IllegalArgumentException> {
            MisconfiguredServer.testBlocking({
                database set Database.Settings()
            }) {
                execute {
                    readsACopy.table().all().toList()
                }
            }
        }
        assertContains(error.message!!, "'countryName' is itself @Denormalized")
    }

    @Test
    fun writing_an_unmarked_field_fails_when_built() {
        val error = assertFailsWith<IllegalArgumentException> { MisconfiguredServer.writesAnUnmarkedField.denormalizations }
        assertContains(error.message!!, "must be marked @Denormalized")
    }

    @Test
    fun calculated_copies_belong_to_the_server() = denoTest {
        val france = DenoCountry(name = "France")
        val spain = DenoCountry(name = "Spain")
        val paris = DenoCity(country = france._id, name = "Paris")
        execute { countryInfo.table().insertMany(listOf(france, spain)) }

        assertEquals("FRANCE", shoutingCityRest.insert.test(null, paris.copy(countryName = "forged")).countryName)
        assertEquals("SPAIN", shoutingCityRest.modify.test(paris._id, null, Modification { it.country assign spain._id }).countryName)
        assertFailsWith<BadRequestException> {
            shoutingCityRest.modify.test(paris._id, null, Modification { it.countryName assign "forged" })
        }
        // Marked @Denormalized, but no denormalization of this model writes it, so callers may.
        assertEquals("kept", shoutingCityRest.modify.test(paris._id, null, Modification { it.countryNameWhenAssigned assign "kept" }).countryNameWhenAssigned)
    }

    @Test
    fun each_write_fetches_each_referenced_row_once() = denoTest {
        val france = DenoCountry(name = "France")
        val spain = DenoCountry(name = "Spain")
        val paris = DenoCity(country = france._id, name = "Paris")
        execute { countedCountryInfo.table().insertMany(listOf(france, spain)) }
        suspend fun readsDuring(action: suspend () -> Unit): Int {
            countryReads.set(0)
            action()
            return countryReads.get()
        }

        assertEquals(1, readsDuring { countedCityRest.insert.test(null, paris) })
        assertEquals(2, readsDuring {
            countedCityRest.insertBulk.test(null, listOf(DenoCity(country = france._id), DenoCity(country = spain._id)))
        })
        // Rows sharing a reference still fetch it once each.
        assertEquals(2, readsDuring {
            countedCityRest.insertBulk.test(null, listOf(DenoCity(country = france._id), DenoCity(country = france._id)))
        })
        assertEquals(1, readsDuring { countedCityRest.upsert.test(Uuid.random(), null, DenoCity(country = spain._id)) })
        assertEquals(1, readsDuring { countedCityRest.upsert.test(paris._id, null, paris.copy(country = spain._id)) })
        assertEquals(1, readsDuring { countedCityRest.replace.test(paris._id, null, paris) })
        assertEquals(1, readsDuring { countedCityRest.modify.test(paris._id, null, Modification { it.country assign spain._id }) })
        assertEquals(1, readsDuring { execute { countedCityInfo.table().insertOne(DenoCity(country = france._id)) } })
        assertEquals("Spain", countedCityRest.detail.test(paris._id, null, Unit).countryName)
    }

    @Test
    fun a_reference_set_below_the_denormalizing_layer_is_not_followed() = denoTest {
        val spain = DenoCountry(name = "Spain")
        execute { countryInfo.table().insertMany(listOf(spain, atlantis)) }

        val city = movedByHookCityRest.insert.test(null, DenoCity(country = spain._id, name = "Madrid"))

        // Pinned, not wanted: hooks that set a reference belong in prePermissionsForUser.
        assertEquals(atlantis._id, city.country)
        assertEquals("Spain", city.countryName)
    }

    @Test
    fun block_target_outside_its_references_nullable_parent_fails_when_built() {
        val error = assertFailsWith<IllegalArgumentException> { MisconfiguredServer.copiesOutsideTheNullableParent.denormalizations }
        assertContains(error.message!!, "must be inside job")
    }

    @Test
    fun changing_the_reference_recalculates() = denoTest {
        val france = DenoCountry(name = "France")
        val spain = DenoCountry(name = "Spain")
        val paris = DenoCity(country = france._id, name = "Paris")
        val madrid = DenoCity(country = spain._id, name = "Madrid")
        val person = DenoPerson(city = paris._id)
        execute {
            countryInfo.table().insert(listOf(france, spain))
            cityInfo.table().insert(listOf(paris, madrid))
            personInfo.table().insertOne(person)
            personInfo.table().updateOneById(person._id, Modification { it.city assign madrid._id })
        }

        execute {
            assertEquals("Spain", personInfo.table().get(person._id)!!.countryName)
        }
    }

    @Test
    fun missing_reference_is_rejected() = denoTest {
        assertFailsWith<BadRequestException> {
            execute { cityInfo.table().insertOne(DenoCity(country = Uuid.random(), name = "Atlantis")) }
        }
    }

    @Test
    fun optional_reference_follows_the_referenced_model_and_clears_on_delete() = denoTest {
        val france = DenoCountry(name = "France")
        val paris = DenoCity(country = france._id, name = "Paris")
        val home = DenoCity(country = france._id, name = "Lyon")
        val person = DenoPerson(city = home._id)
        execute {
            countryInfo.table().insertOne(france)
            cityInfo.table().insertMany(listOf(paris, home))
            personInfo.table().insertOne(person)
            assertNull(personInfo.table().get(person._id)!!.favoriteCityName)

            personInfo.table().updateOneById(person._id, Modification { it.favoriteCity assign paris._id })
            assertEquals("Paris", personInfo.table().get(person._id)!!.favoriteCityName)

            cityInfo.table().updateOneById(paris._id, Modification { it.name assign "Paname" })
            assertEquals("Paname", personInfo.table().get(person._id)!!.favoriteCityName)

            cityInfo.table().deleteOneById(paris._id)
            val stored = personInfo.table().get(person._id)!!
            assertNull(stored.favoriteCity)
            assertNull(stored.favoriteCityName)
        }
    }

    @Test
    fun refresh_repairs_stale_values() = denoTest {
        val france = DenoCountry(name = "France")
        val paris = DenoCity(country = france._id, name = "Paris")
        val person = DenoPerson(city = paris._id)
        execute {
            countryInfo.table().insertOne(france)
            cityInfo.table().insertOne(paris)
            personInfo.table().insertOne(person)
            personInfo.baseTable().updateOneById(person._id, Modification { it.countryName assign "stale" })

            val applied = personRefresh.refreshAllDenormalizations(includeSnapshots = false)

            assertEquals(setOf(person._id.toString()), applied.keys)
            assertEquals("France", personInfo.table().get(person._id)!!.countryName)
        }
    }

    @Test
    fun refresh_keeps_snapshot_values_unless_asked() = denoTest {
        val france = DenoCountry(name = "France")
        val paris = DenoCity(country = france._id, name = "Paris")
        execute {
            countryInfo.table().insertOne(france)
            cityInfo.table().insertOne(paris)
            cityInfo.baseTable().updateOneById(paris._id, Modification {
                it.countryName assign "stale"
                it.countryNameWhenAssigned assign "Gaul"
            })

            cityRefresh.refreshAllDenormalizations(includeSnapshots = false)
            val kept = cityInfo.table().get(paris._id)!!
            assertEquals("France", kept.countryName)
            assertEquals("Gaul", kept.countryNameWhenAssigned)

            cityRefresh.refreshAllDenormalizations(includeSnapshots = true)
            assertEquals("France", cityInfo.table().get(paris._id)!!.countryNameWhenAssigned)
        }
    }

    @Test
    fun refresh_skips_rows_with_missing_references() = denoTest {
        val france = DenoCountry(name = "France")
        val paris = DenoCity(country = france._id, name = "Paris")
        val stale = DenoPerson(city = paris._id, country = france._id, countryName = "stale")
        val orphan = DenoPerson(city = Uuid.random(), country = Uuid.random())
        execute {
            countryInfo.table().insertOne(france)
            cityInfo.table().insertOne(paris)
            personInfo.baseTable().insert(listOf(stale, orphan))

            val applied = personRefresh.refreshAllDenormalizations(includeSnapshots = false)

            assertEquals(setOf(stale._id.toString()), applied.keys)
            assertEquals("France", personInfo.table().get(stale._id)!!.countryName)
        }
    }
}

@Queryable
data class DenoCountry(
    override val _id: Uuid = Uuid.random(),
    val name: String = "",
) : HasId<Uuid>

@Queryable
data class DenoCity(
    override val _id: Uuid = Uuid.random(),
    val country: Uuid,
    val name: String = "",
    @Denormalized val countryName: String = "",
    @Denormalized val countryNameWhenAssigned: String = "",
) : HasId<Uuid>

@Queryable
data class DenoPerson(
    override val _id: Uuid = Uuid.random(),
    val city: Uuid,
    @Denormalized val country: Uuid = Uuid.NIL,
    @Denormalized val countryName: String = "",
    val favoriteCity: Uuid? = null,
    @Denormalized val favoriteCityName: String? = null,
    val job: DenoJob? = null,
) : HasId<Uuid>

@Queryable
data class DenoJob(
    val city: Uuid,
    @Denormalized val cityName: String = "",
)

@Queryable
data class VetRoot(
    val name: String = "",
    val inner: VetInner = VetInner(),
    val maybe: VetInner? = null,
    val tags: List<String> = listOf(),
)

@Queryable
data class VetInner(
    val value: Int = 0,
    val label: String = "",
)
