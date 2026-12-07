package com.estacionamiento.app.data

import android.content.Context
import android.database.sqlite.SQLiteDatabase
import androidx.test.core.app.ApplicationProvider
import com.estacionamiento.app.data.db.AppDatabase
import com.estacionamiento.domain.sync.AuthorizationKind
import com.estacionamiento.domain.sync.AuthorizationState
import kotlinx.coroutines.test.runTest
import org.json.JSONObject
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import java.io.File

/**
 * Migración 8 → 9 desde el esquema v8 real exportado: solo agrega el vencimiento de las
 * solicitudes de autorización, vacío. Una solicitud autorizada que ya estaba sigue igual y
 * espera a que el servidor informe su plazo.
 */
@RunWith(RobolectricTestRunner::class)
class Migration8To9Test {
    private val context: Context = ApplicationProvider.getApplicationContext()
    private val dbName = "migration-8-9-test.db"
    private var db: AppDatabase? = null

    @Before
    fun setUp() {
        context.deleteDatabase(dbName)
        createVersion8WithAnAuthorizedRequest()
    }

    @After
    fun tearDown() {
        db?.close()
        context.deleteDatabase(dbName)
    }

    @Test
    fun addsAnEmptyDeadlineAndKeepsTheRequest() = runTest {
        val database = AppDatabase.build(context, dbName).also { db = it }
        val r = database.authorizationRequestDao().getByUuid(REQUEST)!!
        assertEquals(AuthorizationKind.EXIT_WITH_BALANCE, r.kind)
        assertEquals(AuthorizationState.AUTHORIZED, r.state)
        assertEquals("""{"maxBalanceClp":400}""", r.payload)
        assertNull("el plazo llega con la próxima consulta al servidor", r.expiresAt)
        database.authorizationRequestDao().update(r.copy(expiresAt = 5_000))
        assertEquals(5_000L, database.authorizationRequestDao().getByUuid(REQUEST)!!.expiresAt)
    }

    private fun createVersion8WithAnAuthorizedRequest() {
        val schema = JSONObject(File(SCHEMA_V8).readText()).getJSONObject("database")
        val file = context.getDatabasePath(dbName).apply { parentFile?.mkdirs() }
        val raw = SQLiteDatabase.openOrCreateDatabase(file, null)
        try {
            val entities = schema.getJSONArray("entities")
            for (i in 0 until entities.length()) {
                val e = entities.getJSONObject(i)
                val table = e.getString("tableName")
                raw.execSQL(e.getString("createSql").replace("\${TABLE_NAME}", table))
                val indices = e.optJSONArray("indices") ?: continue
                for (j in 0 until indices.length()) {
                    raw.execSQL(indices.getJSONObject(j).getString("createSql").replace("\${TABLE_NAME}", table))
                }
            }
            val setup = schema.getJSONArray("setupQueries")
            for (i in 0 until setup.length()) raw.execSQL(setup.getString(i))
            raw.execSQL("INSERT OR REPLACE INTO room_master_table (id,identity_hash) VALUES(42, '${schema.getString("identityHash")}')")
            raw.execSQL(
                "INSERT INTO authorization_request (id,uuid,kind,stayId,stayUuid,reason,payload,requesterRef,deviceId," +
                    "requestedAt,state,updatedAt) VALUES(1,'$REQUEST','EXIT_WITH_BALANCE',1," +
                    "'5a000000-0000-4000-8000-000000000001','PRUEBA paga mañana','{\"maxBalanceClp\":400}'," +
                    "'${TestSession.OWNER}','dispositivo',3,'AUTHORIZED',3)"
            )
            raw.version = 8
        } finally {
            raw.close()
        }
    }

    private companion object {
        const val SCHEMA_V8 = "schemas/com.estacionamiento.app.data.db.AppDatabase/8.json"
        const val REQUEST = "a0000000-0000-4000-8000-000000000001"
    }
}
