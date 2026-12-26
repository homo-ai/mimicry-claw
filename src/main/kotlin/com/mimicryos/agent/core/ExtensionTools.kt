package com.mimicryos.agent.core

import com.mimicryos.agent.hooks.HookContext
import com.mimicryos.agent.hooks.HookManager
import com.mimicryos.agent.hooks.HookResult
import com.mimicryos.agent.plan.PlanModeManager
import com.mimicryos.agent.skills.SkillManager
import com.mimicryos.agent.subagent.SubagentManager
import com.mimicryos.agent.tools.AgentInput
import com.mimicryos.agent.tools.AgentOutput
import com.mimicryos.agent.tools.EnterPlanModeInput
import com.mimicryos.agent.tools.EnterPlanModeOutput
import com.mimicryos.agent.tools.ExitPlanModeInput
import com.mimicryos.agent.tools.ExitPlanModeOutput
import com.mimicryos.agent.tools.SkillInput
import com.mimicryos.agent.tools.SkillOutput
import kotlinx.coroutines.async
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.supervisorScope

/**
 * Runtime-wired tool pool for an agent session.
 *
 * These wrappers are bound to live managers. The static stubs in
 * `ToolRegistry.createDefault()` keep `isImplemented = false` (their tests assert
 * they never claim to work standalone), while a session with a real
 * SkillManager / SubagentManager / PlanModeManager advertises the wired versions.
 */
class ExtensionToolBinder(
    private val skillManager: SkillManager? = null,
    private val subagentManager: SubagentManager? = null,
    private val planModeManager: PlanModeManager? = null,
    private val cwd: String,
    private val model: String,
    private val providerId: String,
) {
    fun extraTools(): List<Tool<*, *>> = buildList {
        if (skillManager != null) {
            add(WiredSkillTool(skillManager))
            add(WiredSkillInvocationTool(skillManager))
        }
        if (subagentManager != null) {
            add(WiredAgentTool(subagentManager, cwd, model, providerId))
        }
        if (planModeManager != null) {
            add(WiredEnterPlanModeTool(planModeManager, cwd))
            add(WiredExitPlanModeTool(planModeManager))
        }
    }
}

class WiredSkillTool(private val skillManager: SkillManager) : Tool<SkillInput, SkillOutput> {
    override val name = "Skill"
    override val isImplemented = true
    override val inputSchema = object : ToolInputSchema {}
    override val inputJSONSchema = ToolInputJSONSchema(
        properties = mapOf(
            "skill_name" to mapOf("type" to "string", "description" to "Skill name from the available skills"),
            "args" to mapOf("type" to "string", "description" to "Optional arguments JSON object"),
        ),
        required = listOf("skill_name"),
    )
    override fun parseInput(input: Map<String, String>) = SkillInput(input["skill_name"] ?: error("Missing skill_name"), emptyMap())
    override suspend fun call(args: SkillInput, context: ToolUseContext, canUseTool: CanUseToolFn, parentMessage: Message.Assistant, onProgress: ToolCallProgress<ToolProgressData>?): ToolResult<SkillOutput> {
        val skill = skillManager.getSkill(args.skill_name)
            ?: return ToolResult(SkillOutput("", emptyList(), error = "Skill not found: ${args.skill_name}"))
        val body = skill.content.replace("\$ARGUMENTS", args.args.entries.joinToString(" ") { it.value })
        return ToolResult(SkillOutput(body, listOf(skill.name)))
    }
    override suspend fun description(input: SkillInput, options: DescriptionOptions) = "Load instructions for a skill"
    override fun mapToolResultToToolResultBlockParam(content: SkillOutput, toolUseID: String) =
        ToolResultBlockParam(listOf(ResultContent.Text(content.error ?: content.content)), isError = content.error != null)
    override fun prompt(options: PromptOptions) = skillManager.buildPrompt()
    override fun userFacingName(input: SkillInput) = "Skill(${input.skill_name})"
}

class WiredSkillInvocationTool(private val skillManager: SkillManager) : Tool<SkillRunInput, SkillRunOutput> {
    override val name = "RunSkill"
    override val isImplemented = true
    override val inputSchema = object : ToolInputSchema {}
    override val inputJSONSchema = ToolInputJSONSchema(
        properties = mapOf(
            "skill_name" to mapOf("type" to "string"),
            "input" to mapOf("type" to "string"),
        ),
        required = listOf("skill_name"),
    )
    override fun parseInput(input: Map<String, String>) = SkillRunInput(input["skill_name"] ?: "", input["input"] ?: "")
    override suspend fun call(args: SkillRunInput, context: ToolUseContext, canUseTool: CanUseToolFn, parentMessage: Message.Assistant, onProgress: ToolCallProgress<ToolProgressData>?): ToolResult<SkillRunOutput> {
        val result = skillManager.executeSkill(args.skill_name, args.input)
        return ToolResult(SkillRunOutput(result.output, error = if (result.success) null else result.message))
    }
    override suspend fun description(input: SkillRunInput, options: DescriptionOptions) = "Execute a skill's script (if present) and return its instructions"
    override fun mapToolResultToToolResultBlockParam(content: SkillRunOutput, toolUseID: String) =
        ToolResultBlockParam(listOf(ResultContent.Text(content.error ?: content.output)), isError = content.error != null)
    override fun prompt(options: PromptOptions) = "Run a skill and get its script output"
    override fun userFacingName(input: SkillRunInput) = "RunSkill(${input.skill_name})"
}

data class SkillRunInput(val skillName: String, val input: String)
data class SkillRunOutput(val output: String, val error: String? = null)

class WiredAgentTool(
    private val subagentManager: SubagentManager,
    private val cwd: String,
    private val model: String,
    private val providerId: String,
) : Tool<AgentInput, AgentOutput> {
    override val name = "Agent"
    override val isImplemented = true
    override val inputSchema = object : ToolInputSchema {}
    override val inputJSONSchema = ToolInputJSONSchema(
        properties = mapOf(
            "description" to mapOf("type" to "string", "description" to "Short description of the delegated task"),
            "prompt" to mapOf("type" to "string", "description" to "Complete task prompt for the subagent"),
            "subagent_type" to mapOf("type" to "string", "description" to "Optional agent type label"),
        ),
        required = listOf("description", "prompt"),
    )
    override fun parseInput(input: Map<String, String>) = AgentInput(
        input["description"] ?: "",
        input["prompt"] ?: error("Missing prompt"),
        null,
        input["agent_type"],
        input["subagent_type"],
    )
    override suspend fun call(args: AgentInput, context: ToolUseContext, canUseTool: CanUseToolFn, parentMessage: Message.Assistant, onProgress: ToolCallProgress<ToolProgressData>?): ToolResult<AgentOutput> {
        val config = SubagentManager.SubagentConfig(
            agentType = args.subagent_type ?: args.agent_type ?: "general",
            model = model,
            providerId = providerId,
            cwd = context.options.cwd ?: cwd,
            permissionMode = "default",
        )
        val result = subagentManager.executeTask(SubagentManager.SubagentTask(config = config, prompt = args.prompt))
        return ToolResult(
            if (result.success) AgentOutput(result.agentId, model, result.output)
            else AgentOutput(result.agentId, model, result.output, error = result.error ?: "Subagent failed")
        )
    }
    override suspend fun description(input: AgentInput, options: DescriptionOptions) = "Delegate a bounded task to a subagent"
    override fun mapToolResultToToolResultBlockParam(content: AgentOutput, toolUseID: String) =
        ToolResultBlockParam(listOf(ResultContent.Text(content.error ?: content.result)), isError = content.error != null)
    override fun prompt(options: PromptOptions) = "Launch a subagent with the same permission rules as the main agent."
    override fun userFacingName(input: AgentInput) = "Agent(${input.description})"
}

class WiredEnterPlanModeTool(private val planModeManager: PlanModeManager, private val cwd: String) : Tool<EnterPlanModeInput, EnterPlanModeOutput> {
    override val name = "EnterPlanMode"
    override val isImplemented = true
    override val inputSchema = object : ToolInputSchema {}
    override val inputJSONSchema = ToolInputJSONSchema(
        properties = mapOf("prompt" to mapOf("type" to "string")),
        required = listOf("prompt"),
    )
    override fun parseInput(input: Map<String, String>) = EnterPlanModeInput(input["prompt"] ?: "plan")
    override suspend fun call(args: EnterPlanModeInput, context: ToolUseContext, canUseTool: CanUseToolFn, parentMessage: Message.Assistant, onProgress: ToolCallProgress<ToolProgressData>?): ToolResult<EnterPlanModeOutput> {
        planModeManager.enterPlanMode(args.prompt, context.options.cwd ?: cwd)
        return ToolResult(EnterPlanModeOutput(true, null))
    }
    override suspend fun description(input: EnterPlanModeInput, options: DescriptionOptions) = "Enter plan mode"
    override fun mapToolResultToToolResultBlockParam(content: EnterPlanModeOutput, toolUseID: String) =
        ToolResultBlockParam(listOf(ResultContent.Text(content.error ?: "Entered plan mode. Use ExitPlanMode when the plan is ready.")), isError = content.error != null)
    override fun prompt(options: PromptOptions) = "Enter plan mode to design changes before editing"
}

class WiredExitPlanModeTool(private val planModeManager: PlanModeManager) : Tool<ExitPlanModeInput, ExitPlanModeOutput> {
    override val name = "ExitPlanMode"
    override val isImplemented = true
    override val inputSchema = object : ToolInputSchema {}
    override val inputJSONSchema = ToolInputJSONSchema(
        properties = mapOf("plan" to mapOf("type" to "string", "description" to "Final plan summary")),
        required = listOf("plan"),
    )
    override fun parseInput(input: Map<String, String>) = ExitPlanModeInput(input["plan"] ?: "")
    override suspend fun call(args: ExitPlanModeInput, context: ToolUseContext, canUseTool: CanUseToolFn, parentMessage: Message.Assistant, onProgress: ToolCallProgress<ToolProgressData>?): ToolResult<ExitPlanModeOutput> {
        val active = planModeManager.getActivePlan()
            ?: return ToolResult(ExitPlanModeOutput(false, "", error = "No active plan to exit"))
        planModeManager.addStep(active.id, PlanModeManager.PlanStep(description = args.plan))
        val submitted = planModeManager.submitPlan(active.id) ?: return ToolResult(ExitPlanModeOutput(false, "", error = "Plan submission failed"))
        val approved = planModeManager.approvePlan(submitted.id)
        val ok = approved.mode == PlanModeManager.PlanMode.EXECUTING
        return ToolResult(ExitPlanModeOutput(ok, submitted.id, error = if (ok) null else approved.message))
    }
    override suspend fun description(input: ExitPlanModeInput, options: DescriptionOptions) = "Exit plan mode"
    override fun mapToolResultToToolResultBlockParam(content: ExitPlanModeOutput, toolUseID: String) =
        ToolResultBlockParam(listOf(ResultContent.Text(content.error ?: "Plan submitted and exited plan mode")), isError = content.error != null)
    override fun prompt(options: PromptOptions) = "Exit plan mode with the final plan"
}
