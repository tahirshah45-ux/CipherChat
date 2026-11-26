package com.example.data.local

import android.content.Context
import androidx.room.Database
import androidx.room.Room
import androidx.room.RoomDatabase

@Database(
    entities = [PeerChannelEntity::class, EncryptedMessageEntity::class],
    version = 1,
    exportSchema = false
)
abstract class CipherChatDatabase : RoomDatabase() {
    abstract fun peerChannelDao(): PeerChannelDao
    abstract fun encryptedMessageDao(): EncryptedMessageDao

    companion object {
        @Volatile
        private var instance: CipherChatDatabase? = null

        fun getInstance(context: Context): CipherChatDatabase {
            return instance ?: synchronized(this) {
                instance ?: Room.databaseBuilder(
                    context.applicationContext,
                    CipherChatDatabase::class.java,
                    "cipherchat_offline_vault.db"
                )
                    .fallbackToDestructiveMigration(dropAllTables = true)
                    .build()
                    .also { instance = it }
            }
        }
    }
}
