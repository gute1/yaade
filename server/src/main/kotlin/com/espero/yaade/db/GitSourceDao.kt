package com.espero.yaade.db

import com.espero.yaade.model.db.GitSourceDb
import com.j256.ormlite.support.ConnectionSource

class GitSourceDao(connectionSource: ConnectionSource) :
    BaseDao<GitSourceDb>(connectionSource, GitSourceDb::class.java) {

    fun getByCollectionId(collectionId: Long): GitSourceDb? {
        return dao.queryForEq("collectionId", collectionId).getOrNull(0)
    }
}
