package app.werkbank.database

import org.jetbrains.exposed.v1.core.ReferenceOption
import org.jetbrains.exposed.v1.core.dao.id.EntityID
import org.jetbrains.exposed.v1.core.dao.id.UuidTable
import org.jetbrains.exposed.v1.dao.UuidEntity
import org.jetbrains.exposed.v1.dao.UuidEntityClass
import org.jetbrains.exposed.v1.datetime.CurrentTimestamp
import org.jetbrains.exposed.v1.datetime.timestamp
import kotlin.uuid.Uuid

class Service(id: EntityID<Uuid>): UuidEntity(id) {
    companion object: UuidEntityClass<Service>(Services)
    var serviceKey by Services.serviceKey
    var project by Project referencedOn Services.project
    var createdAt by Services.createdAt
}

object Services : UuidTable("services") {
    val serviceKey = varchar("service_key", 255)
    val project = reference("project", Projects, onDelete = ReferenceOption.CASCADE)
    val createdAt = timestamp("created_at").defaultExpression(CurrentTimestamp)
}