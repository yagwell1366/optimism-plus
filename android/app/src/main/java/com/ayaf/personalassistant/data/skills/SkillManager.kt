package com.ayaf.personalassistant.data.skills

import android.content.Context
import com.ayaf.personalassistant.memory.DeviceAssistant
import org.json.JSONArray
import org.json.JSONObject

/** Models and local store client for on-device skills and pending AI proposals. */
data class AssistantSkill(
    val id: String,
    val title: String,
    val description: String,
    val instructions: String = "",
    val enabled: Boolean,
    val createdAt: Long,
    val updatedAt: Long,
)

data class SkillProposal(
    val id: String,
    val proposalType: String,
    val targetSkillId: String?,
    val proposedTitle: String,
    val proposedDescription: String,
    val proposedInstructions: String,
    val reason: String,
    val status: String,
    val baseUpdatedAt: Long?,
    val createdAt: Long,
    val reviewedAt: Long?,
)

object SkillManager {
    private fun request(
        method: String,
        path: String,
        body: JSONObject? = null,
    ): JSONObject? = DeviceAssistant.optional(method, path, body?.toString())

    private fun skillFromJson(json: JSONObject): AssistantSkill = AssistantSkill(
        id = json.getString("id"),
        title = json.optString("title"),
        description = json.optString("description"),
        instructions = json.optString("instructions"),
        enabled = json.optBoolean("enabled", true),
        createdAt = json.optLong("created_at", 0L),
        updatedAt = json.optLong("updated_at", 0L),
    )

    private fun proposalFromJson(json: JSONObject): SkillProposal = SkillProposal(
        id = json.getString("id"),
        proposalType = json.optString("proposal_type"),
        targetSkillId = json.optString("target_skill_id").takeIf { it.isNotBlank() },
        proposedTitle = json.optString("proposed_title"),
        proposedDescription = json.optString("proposed_description"),
        proposedInstructions = json.optString("proposed_instructions"),
        reason = json.optString("reason"),
        status = json.optString("status"),
        baseUpdatedAt = json.optLong("base_updated_at", 0L).takeIf { it > 0L },
        createdAt = json.optLong("created_at", 0L),
        reviewedAt = json.optLong("reviewed_at", 0L).takeIf { it > 0L },
    )

    fun listSkills(context: Context): List<AssistantSkill> {
        val response = request("GET", "/skills") ?: return emptyList()
        val skills = response.optJSONArray("skills") ?: JSONArray()
        return List(skills.length()) { index -> skillFromJson(skills.getJSONObject(index)) }
    }

    fun getSkill(context: Context, skillId: String): AssistantSkill? =
        request("GET", "/skills/$skillId")?.let(::skillFromJson)

    fun createSkill(
        context: Context,
        title: String,
        description: String,
        instructions: String,
        enabled: Boolean,
    ): AssistantSkill? {
        val body = JSONObject().apply {
            put("title", title)
            put("description", description)
            put("instructions", instructions)
            put("enabled", enabled)
        }
        return request("POST", "/skills", body)?.let(::skillFromJson)
    }

    fun updateSkill(
        context: Context,
        skillId: String,
        title: String? = null,
        description: String? = null,
        instructions: String? = null,
        enabled: Boolean? = null,
    ): AssistantSkill? {
        val body = JSONObject().apply {
            title?.let { put("title", it) }
            description?.let { put("description", it) }
            instructions?.let { put("instructions", it) }
            enabled?.let { put("enabled", it) }
        }
        return request("PUT", "/skills/$skillId", body)?.let(::skillFromJson)
    }

    fun deleteSkill(context: Context, skillId: String): Boolean =
        request("DELETE", "/skills/$skillId") != null

    fun listProposals(context: Context, status: String? = null): List<SkillProposal> {
        val path = if (status.isNullOrBlank()) "/skill-proposals" else "/skill-proposals?status=$status"
        val response = request("GET", path) ?: return emptyList()
        val proposals = response.optJSONArray("proposals") ?: JSONArray()
        return List(proposals.length()) { index -> proposalFromJson(proposals.getJSONObject(index)) }
    }

    fun getProposal(context: Context, proposalId: String): SkillProposal? =
        request("GET", "/skill-proposals/$proposalId")?.let(::proposalFromJson)

    fun updateProposal(
        context: Context,
        proposalId: String,
        title: String,
        description: String,
        instructions: String,
        reason: String,
        baseUpdatedAt: Long? = null,
    ): SkillProposal? {
        val body = JSONObject().apply {
            put("proposed_title", title)
            put("proposed_description", description)
            put("proposed_instructions", instructions)
            put("reason", reason)
            baseUpdatedAt?.let { put("base_updated_at", it) }
        }
        return request("PUT", "/skill-proposals/$proposalId", body)?.let(::proposalFromJson)
    }

    fun approveProposal(context: Context, proposalId: String): AssistantSkill? {
        val response = request("POST", "/skill-proposals/$proposalId/approve") ?: return null
        val skill = response.optJSONObject("skill") ?: return null
        return skillFromJson(skill)
    }

    fun rejectProposal(context: Context, proposalId: String): Boolean =
        request("POST", "/skill-proposals/$proposalId/reject") != null
}
