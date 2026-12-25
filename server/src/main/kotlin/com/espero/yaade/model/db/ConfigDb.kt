package com.espero.yaade.model.db

import com.j256.ormlite.field.DataType
import com.j256.ormlite.field.DatabaseField
import com.j256.ormlite.table.DatabaseTable
import io.vertx.core.json.JsonArray
import io.vertx.core.json.JsonObject

@DatabaseTable(tableName = "config")
class ConfigDb {

    private constructor()

    @DatabaseField(generatedId = true)
    var id: Long = -1

    @DatabaseField
    lateinit var name: String

    @DatabaseField(dataType = DataType.BYTE_ARRAY)
    lateinit var config: ByteArray

    constructor(name: String, jsonValue: ByteArray) {
        this.name = name
        this.config = jsonValue
    }

    fun getConfig(): JsonObject {
        return JsonObject(config.decodeToString())
    }

    companion object {

        val AUTH_CONFIG = "auth_config"
        val BRANDING_CONFIG = "branding_config"

        fun createEmptyAuthConfig(): ConfigDb {
            val defaultConfig = JsonObject().put("providers", JsonArray()).encode().toByteArray()
            return ConfigDb(AUTH_CONFIG, defaultConfig)
        }

        /**
         * Empty strings rather than absent keys: the client treats "" as "fall back
         * to the built-in title/logo", so an operator can clear a custom value
         * without the config having to distinguish unset from cleared.
         */
        fun createEmptyBrandingConfig(): ConfigDb {
            val defaultConfig = JsonObject().put("title", "").put("logo", "").encode()
                .toByteArray()
            return ConfigDb(BRANDING_CONFIG, defaultConfig)
        }
    }
}
