package com.github.teamjegl.community

import com.github.teamjegl.community.space.JoinPolicy
import com.github.teamjegl.community.space.Permission
import com.github.teamjegl.community.space.SpaceRole
import com.github.teamjegl.community.space.SpaceStatus
import com.github.teamjegl.community.space.SpaceType
import org.assertj.core.api.Assertions.assertThat
import org.junit.jupiter.api.Test
import java.io.File

class ContractExamplesTest {
    @Test
    fun `event examples have their declared validity`() {
        val types = File("contracts/events/examples").listFiles().orEmpty()
        assertThat(types).hasSize(8)
        types.forEach { type ->
            type.listFiles().orEmpty().forEach { example ->
                assertThat(EventContract.errors(type.name, example.readText()).isEmpty())
                    .describedAs(example.path)
                    .isEqualTo(example.name.startsWith("valid-"))
            }
        }
    }

    @Test
    fun `enums and the role mapping equal the contract`() {
        val schemas = OpenApiContract.document.at("/components/schemas")

        fun names(schema: String) = schemas.path(schema).path("enum").map { it.asText() }
        assertThat(SpaceType.entries.map { it.name }).isEqualTo(names("SpaceType"))
        assertThat(SpaceStatus.entries.map { it.name }).isEqualTo(names("SpaceStatus"))
        assertThat(JoinPolicy.entries.map { it.name }).isEqualTo(names("JoinPolicy"))
        assertThat(Permission.entries.map { it.name }).isEqualTo(names("PermissionKey"))
        assertThat(SpaceRole.entries.map { it.name }).isEqualTo(names("SpaceRoleKey"))
        SpaceRole.entries.forEach { role ->
            val expected = schemas.at("/SpaceRoleKey/x-role-permissions/${role.name}").map { it.asText() }
            assertThat(role.permissions.map { it.name }).describedAs(role.name).isEqualTo(expected)
        }
    }
}
