package net.pocketnai.data.local

import android.content.Context
import androidx.room.Database
import androidx.room.Room
import androidx.room.RoomDatabase
import androidx.room.migration.Migration
import androidx.sqlite.db.SupportSQLiteDatabase

/**
 * 本地历史数据库。
 *
 * 只保存文本与文件索引，绝不保存 PNG 二进制，也不保存 Token（规划书 7 与第 10 节）。
 * schema 导出到 `app/schemas`，升级必须写显式迁移，不用破坏性迁移回避问题。
 */
@Database(
    entities = [
        GenerationEntity::class,
        GeneratedImageEntity::class,
        PromptFavoriteEntity::class,
        ReferenceImageEntity::class,
        FavoriteImageEntity::class,
        AnlasTransactionEntity::class,
        ChatConversationEntity::class,
        ChatDraftEntity::class,
        ArtistLabRunEntity::class,
        ArtistLabDrawEntity::class,
        ArtistMixFavoriteEntity::class,
        OpenAiSpendingEntity::class,
    ],
    version = 16,
    exportSchema = true,
)
abstract class PocketNaiDatabase : RoomDatabase() {

    abstract fun artistLabDao(): ArtistLabDao

    abstract fun chatConversationDao(): ChatConversationDao

    abstract fun generationDao(): GenerationDao

    abstract fun promptFavoriteDao(): PromptFavoriteDao

    abstract fun favoriteImageDao(): FavoriteImageDao

    abstract fun anlasTransactionDao(): AnlasTransactionDao

    companion object {
        val MIGRATION_15_16: Migration = object : Migration(15, 16) {
            override fun migrate(db: SupportSQLiteDatabase) {
                db.execSQL("ALTER TABLE generated_images ADD COLUMN deletedAt INTEGER")
                db.execSQL("CREATE INDEX IF NOT EXISTS `index_generated_images_deletedAt` ON `generated_images` (`deletedAt`)")
            }
        }

        val MIGRATION_14_15: Migration = object : Migration(14, 15) {
            override fun migrate(db: SupportSQLiteDatabase) {
                db.execSQL("ALTER TABLE chat_conversations ADD COLUMN pinnedAt INTEGER")
                db.execSQL("CREATE TABLE IF NOT EXISTS chat_drafts (conversationId TEXT NOT NULL PRIMARY KEY, text TEXT NOT NULL, selectionStart INTEGER NOT NULL, selectionEnd INTEGER NOT NULL, attachmentsJson TEXT NOT NULL)")
                db.execSQL("ALTER TABLE generations ADD COLUMN searchPrompt TEXT")
                db.execSQL("CREATE INDEX IF NOT EXISTS index_generated_images_createdAt_ordinal_id ON generated_images(createdAt, ordinal, id)")
                db.query("SELECT id, prompt FROM generations").use { cursor ->
                    while (cursor.moveToNext()) db.execSQL("UPDATE generations SET searchPrompt = ? WHERE id = ?",
                        arrayOf(net.pocketnai.domain.model.GallerySearch.normalize(cursor.getString(1)), cursor.getString(0)))
                }
            }
        }
        val MIGRATION_13_14: Migration = object : Migration(13, 14) {
            override fun migrate(db: SupportSQLiteDatabase) {
                db.execSQL("ALTER TABLE generations ADD COLUMN generationDurationMillis INTEGER")
                db.execSQL("ALTER TABLE generations ADD COLUMN effort TEXT")
                OpenAiSpendingEntity.install(db, backfill = true)
            }
        }
        val MIGRATION_12_13: Migration = object : Migration(12, 13) {
            override fun migrate(db: SupportSQLiteDatabase) {
                db.execSQL("ALTER TABLE reference_images ADD COLUMN sourceImageId TEXT")
            }
        }
        val MIGRATION_11_12: Migration = object : Migration(11, 12) {
            override fun migrate(db: SupportSQLiteDatabase) {
                db.execSQL("ALTER TABLE generations ADD COLUMN openAiParamsJson TEXT")
            }
        }
        private const val DATABASE_NAME = "pocketnai.db"

        /** 只加可空列，保留全部历史与图片外键。旧记录在详情读取时从 PNG 恢复角色。 */
        val MIGRATION_7_8: Migration = object : Migration(7, 8) {
            override fun migrate(db: SupportSQLiteDatabase) {
                db.execSQL("ALTER TABLE generations ADD COLUMN charactersJson TEXT")
            }
        }

        /**
         * v1 → v2：新增质量标签档位列。
         *
         * 用 `ADD COLUMN` 而不是重建表。原因见 [GenerationEntity.qualityTags]：
         * `generated_images` 通过外键 ON DELETE CASCADE 引用 `generations`，
         * 一旦 DROP 或 RENAME 这张表，已生成的图片记录会被连带删除 —— 对用户来说
         * 就是历史凭空消失。增量加列没有这个风险。
         *
         * 回填规则：v1 只有布尔开关，打开时对应 Standard，关闭时对应 None。
         */
        val MIGRATION_1_2: Migration = object : Migration(1, 2) {
            override fun migrate(db: SupportSQLiteDatabase) {
                db.execSQL("ALTER TABLE generations ADD COLUMN qualityTags TEXT")
                db.execSQL(
                    """
                    UPDATE generations
                    SET qualityTags = CASE WHEN qualityTagsEnabled = 1 THEN 'STANDARD' ELSE 'NONE' END
                    """.trimIndent(),
                )
            }
        }

        /**
         * v2 → v3：新增收藏提示词的独立新表。
         *
         * 这次只 `CREATE TABLE`，不触碰 `generations` / `generated_images`，
         * 因此没有 v1→v2 那种"重建父表会级联删掉用户图片"的风险 ——
         * 但**新增表同样必须写出与 Room 期望完全一致的列定义**
         * （列名、类型、NOT NULL、主键），否则打开数据库时的 schema 校验会失败并抛出异常。
         */
        val MIGRATION_2_3: Migration = object : Migration(2, 3) {
            override fun migrate(db: SupportSQLiteDatabase) {
                db.execSQL(
                    """
                    CREATE TABLE IF NOT EXISTS `prompt_favorites` (
                        `id` TEXT NOT NULL,
                        `kind` TEXT NOT NULL,
                        `name` TEXT NOT NULL,
                        `content` TEXT NOT NULL,
                        `category` TEXT NOT NULL,
                        `target` TEXT NOT NULL,
                        `createdAt` INTEGER NOT NULL,
                        `updatedAt` INTEGER NOT NULL,
                        `lastUsedAt` INTEGER NOT NULL,
                        PRIMARY KEY(`id`)
                    )
                    """.trimIndent(),
                )
            }
        }

        /**
         * v3 → v4：新增参考图表，并给 `generations` 加一列生成模式。
         *
         * 两处都是纯加法：
         * - 新表 `reference_images` 用 `CREATE TABLE`，列定义必须与
         *   [ReferenceImageEntity] 完全一致（列名、类型、NOT NULL、主键），否则打开数据库时校验会失败；
         * - `generations` 只 `ADD COLUMN`，**不重建**（原因见 [MIGRATION_1_2]）。
         *   新列不带默认值、声明成可空，这是 Room 的默认值比对陷阱的规避方式；
         *   老记录靠一次 `UPDATE` 回填成 TXT2IMG，语义上它们确实都是纯文生图。
         */
        val MIGRATION_3_4: Migration = object : Migration(3, 4) {
            override fun migrate(db: SupportSQLiteDatabase) {
                db.execSQL("ALTER TABLE generations ADD COLUMN mode TEXT")
                db.execSQL("UPDATE generations SET mode = 'TXT2IMG' WHERE mode IS NULL")
                db.execSQL(
                    """
                    CREATE TABLE IF NOT EXISTS `reference_images` (
                        `id` TEXT NOT NULL,
                        `generationId` TEXT NOT NULL,
                        `role` TEXT NOT NULL,
                        `ordinal` INTEGER NOT NULL,
                        `relativePath` TEXT NOT NULL,
                        `width` INTEGER NOT NULL,
                        `height` INTEGER NOT NULL,
                        `byteSize` INTEGER NOT NULL,
                        `sha256` TEXT NOT NULL,
                        `strength` REAL,
                        `informationExtracted` REAL,
                        `secondaryStrength` REAL,
                        `directorKind` TEXT,
                        `vibeRelativePath` TEXT,
                        `createdAt` INTEGER NOT NULL,
                        PRIMARY KEY(`id`),
                        FOREIGN KEY(`generationId`) REFERENCES `generations`(`id`)
                            ON UPDATE NO ACTION ON DELETE CASCADE
                    )
                    """.trimIndent(),
                )
                db.execSQL(
                    "CREATE INDEX IF NOT EXISTS `index_reference_images_generationId` " +
                        "ON `reference_images` (`generationId`)",
                )
            }
        }

        /**
         * 自定义分辨率：`generations` 上补两列记录**最终尺寸**。
         *
         * - 只 `ADD COLUMN`，**不重建表**（`generated_images` 有级联外键，重建会连带删图）；
         * - 两列都可空且不带默认值，老记录保持 NULL，读取时按"不裁切"降级；
         * - `width/height` 仍然是**请求画布**，计费与复现都以它为准；
         *   `outputWidth/outputHeight` 才是用户要的最终尺寸。
         *
         * 刻意不存裁切原点：居中裁切是确定规则（奇数像素固定多给右下 1 px），
         * 由 `ResolutionPlanner` 从两个尺寸算出来，存下来反而多一个可能与规则不一致的事实源。
         */
        val MIGRATION_4_5: Migration = object : Migration(4, 5) {
            override fun migrate(db: SupportSQLiteDatabase) {
                db.execSQL("ALTER TABLE generations ADD COLUMN outputWidth INTEGER")
                db.execSQL("ALTER TABLE generations ADD COLUMN outputHeight INTEGER")
            }
        }

        /**
         * 画廊收藏：新增收藏图片表。
         *
         * 只有 `CREATE TABLE` + `CREATE INDEX`，**不触碰任何既有表** —— 收藏是纯增量功能，
         * 没有理由让 `generations` / `generated_images` 承担迁移风险
         * （那两张表被 `ON DELETE CASCADE` 拴在一起，重建父表会连带删掉用户的图片记录）。
         *
         * 列定义必须与 [FavoriteImageEntity] 完全一致（列名、类型、NOT NULL、主键、外键），
         * 否则打开数据库时的 schema 校验会失败。外键的三个属性也不能省：
         * Room 会把 `onDelete` 一起比对，写成 NO ACTION 就会校验不过。
         *
         * 刻意不给 imageId 建额外索引：它是主键，本身已是索引，
         * 外键的"子列未建索引"检查认主键，多建一个纯属浪费。
         */
        val MIGRATION_5_6: Migration = object : Migration(5, 6) {
            override fun migrate(db: SupportSQLiteDatabase) {
                db.execSQL(
                    """
                    CREATE TABLE IF NOT EXISTS `favorite_images` (
                        `imageId` TEXT NOT NULL,
                        `createdAt` INTEGER NOT NULL,
                        PRIMARY KEY(`imageId`),
                        FOREIGN KEY(`imageId`) REFERENCES `generated_images`(`id`)
                            ON UPDATE NO ACTION ON DELETE CASCADE
                    )
                    """.trimIndent(),
                )
            }
        }

        /**
         * v6 → v7：新增 Anlas 消耗流水账目表。
         *
         * 只 `CREATE TABLE` + `CREATE INDEX`，不触碰任何既有表。
         * 列定义必须与 [AnlasTransactionEntity] 完全一致。
         */
        val MIGRATION_6_7: Migration = object : Migration(6, 7) {
            override fun migrate(db: SupportSQLiteDatabase) {
                db.execSQL(
                    """
                    CREATE TABLE IF NOT EXISTS `anlas_transactions` (
                        `id` TEXT NOT NULL,
                        `accountFingerprint` TEXT NOT NULL,
                        `generationId` TEXT,
                        `actionType` TEXT NOT NULL,
                        `anlasSpent` INTEGER NOT NULL,
                        `v5AllowanceDelta` INTEGER,
                        `balanceAfter` INTEGER,
                        `description` TEXT NOT NULL,
                        `createdAt` INTEGER NOT NULL,
                        PRIMARY KEY(`id`)
                    )
                    """.trimIndent(),
                )
                db.execSQL(
                    "CREATE INDEX IF NOT EXISTS `index_anlas_transactions_createdAt` " +
                        "ON `anlas_transactions` (`createdAt`)",
                )
            }
        }

        /** v8 → v9 只增加独立对话表，既有图片历史表保持原样。 */
        val MIGRATION_8_9 = object : Migration(8, 9) {
            override fun migrate(db: SupportSQLiteDatabase) {
                db.execSQL("CREATE TABLE IF NOT EXISTS `chat_conversations` (`id` TEXT NOT NULL, `title` TEXT NOT NULL, `updatedAt` INTEGER NOT NULL, `entriesJson` TEXT NOT NULL, PRIMARY KEY(`id`))")
            }
        }

        /** 独立实验表，只新增，不重建历史。图片清理后抽卡记录保留，图片索引置空。 */
        val MIGRATION_9_10 = object : Migration(9, 10) {
            override fun migrate(db: SupportSQLiteDatabase) {
                db.execSQL("CREATE TABLE IF NOT EXISTS `artist_lab_runs` (`id` TEXT NOT NULL, `createdAt` INTEGER NOT NULL, `configJson` TEXT NOT NULL, `status` TEXT NOT NULL, `message` TEXT NOT NULL, PRIMARY KEY(`id`))")
                db.execSQL("CREATE TABLE IF NOT EXISTS `artist_lab_draws` (`id` TEXT NOT NULL, `runId` TEXT NOT NULL, `ordinal` INTEGER NOT NULL, `mixJson` TEXT NOT NULL, `status` TEXT NOT NULL, `generationId` TEXT, `imageId` TEXT, `message` TEXT NOT NULL, PRIMARY KEY(`id`), FOREIGN KEY(`runId`) REFERENCES `artist_lab_runs`(`id`) ON UPDATE NO ACTION ON DELETE CASCADE, FOREIGN KEY(`imageId`) REFERENCES `generated_images`(`id`) ON UPDATE NO ACTION ON DELETE SET NULL)")
                db.execSQL("CREATE INDEX IF NOT EXISTS `index_artist_lab_draws_runId` ON `artist_lab_draws` (`runId`)")
                db.execSQL("CREATE INDEX IF NOT EXISTS `index_artist_lab_draws_imageId` ON `artist_lab_draws` (`imageId`)")
                db.execSQL("CREATE TABLE IF NOT EXISTS `artist_lab_mix_favorites` (`prompt` TEXT NOT NULL, `createdAt` INTEGER NOT NULL, PRIMARY KEY(`prompt`))")
            }
        }

        val MIGRATION_10_11 = object : Migration(10, 11) {
            override fun migrate(db: SupportSQLiteDatabase) {
                db.execSQL("ALTER TABLE generations ADD COLUMN useCharacterCoordinates INTEGER")
            }
        }

        fun build(context: Context): PocketNaiDatabase =
            Room.databaseBuilder(
                context.applicationContext,
                PocketNaiDatabase::class.java,
                DATABASE_NAME,
            )
                .addMigrations(
                    MIGRATION_1_2,
                    MIGRATION_2_3,
                    MIGRATION_3_4,
                    MIGRATION_4_5,
                    MIGRATION_5_6,
                    MIGRATION_6_7,
                    MIGRATION_7_8,
                    MIGRATION_8_9,
                    MIGRATION_9_10,
                    MIGRATION_10_11,
                    MIGRATION_11_12,
                    MIGRATION_12_13,
                    MIGRATION_13_14,
                    MIGRATION_14_15,
                    MIGRATION_15_16,
                )
                .addCallback(OpenAiSpendingEntity.callback)
                .build()
    }
}
