package com.jeffers.phonediary.data

import android.content.Context
import androidx.sqlite.db.framework.FrameworkSQLiteOpenHelperFactory
import androidx.test.core.app.ApplicationProvider
import com.jeffers.phonediary.db.DiaryDatabase
import com.jeffers.phonediary.db.PhoneDiaryDatabase
import org.junit.rules.TestRule
import org.junit.runner.Description
import org.junit.runners.model.Statement
import java.util.UUID

/**
 * A real Room database for one test.
 *
 * Framework SQLite, not SQLCipher: the encrypted page layer is a native Android binary and
 * the JVM gate has no phone under it. Everything above that layer — the schema, the DAOs,
 * the transactions, the facades' ordering and trimming — is the same code the phone runs,
 * so these tests exercise the storage the app actually uses rather than a stand-in. The
 * encryption itself is proved on a device by `EncryptedDatabaseOnDeviceTest`.
 */
class StorageRule : TestRule {
    lateinit var database: PhoneDiaryDatabase
        private set

    private var name: String = ""

    override fun apply(
        base: Statement,
        description: Description,
    ): Statement =
        object : Statement() {
            override fun evaluate() {
                val context = ApplicationProvider.getApplicationContext<Context>()
                name = "test-${UUID.randomUUID()}.db"
                database = DiaryDatabase.open(context, name, FrameworkSQLiteOpenHelperFactory())
                try {
                    base.evaluate()
                } finally {
                    database.close()
                    context.deleteDatabase(name)
                }
            }
        }
}
