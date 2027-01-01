/*
 * This software is in the public domain under CC0 1.0 Universal plus a
 * Grant of Patent License.
 *
 * To the extent possible under law, the author(s) have dedicated all
 * copyright and related and neighboring rights to this software to the
 * public domain worldwide. This software is distributed without any
 * warranty.
 *
 * You should have received a copy of the CC0 Public Domain Dedication
 * along with this software (see the LICENSE.md file). If not, see
 * <http://creativecommons.org/publicdomain/zero/1.0/>.
 */

import groovy.json.JsonSlurper
import org.moqui.Moqui
import org.moqui.context.ExecutionContext
import org.moqui.entity.EntityValue
import org.moqui.impl.llm.tools.EnterSimTool
import org.moqui.impl.llm.LlmClientImpl
import org.moqui.impl.llm.LlmFacadeImpl
import org.moqui.impl.llm.LlmGateway
import org.moqui.impl.llm.SkillIndex
import org.moqui.impl.llm.SkillUseGate
import org.moqui.llm.LlmException
import org.moqui.llm.LlmMessage
import org.moqui.llm.LlmProtocol.ProtocolRequest
import org.moqui.llm.LlmResponse
import org.moqui.llm.LlmTool
import org.moqui.llm.LlmToolCall
import org.moqui.llm.test.FakeLlmProtocol
import spock.lang.IgnoreIf
import spock.lang.Shared
import spock.lang.Specification

@IgnoreIf({
    String runtime = System.getProperty("moqui.runtime") ?: "../runtime"
    String conf = System.getProperty("moqui.conf") ?: "conf/MoquiDevConf.xml"
    File direct = new File(conf)
    File nested = new File(runtime, conf.startsWith("conf/") ? conf : "conf/" + new File(conf).name)
    !direct.exists() && !nested.exists() && !new File(runtime, "conf/MoquiDevConf.xml").exists()
})
class LlmSkillAgentTests extends Specification {
    @Shared ExecutionContext ec

    def setupSpec() {
        ec = Moqui.getExecutionContext()
        boolean d = ec.artifactExecution.disableAuthz()
        boolean b = ec.transaction.begin(null)
        try {
            ensureEnum("LlmSkillStatus", "LsksActive", "Active")
            ensureEnum("LlmSkillStatus", "LsksProposed", "Proposed")
            ensureEnum("LlmSkillRisk", "LskReversible", "Reversible")
            ensureEnum("LlmSkillRisk", "LskConfirm", "Confirm")
            ensureEnum("LlmSkillProvenance", "LskpSim", "Sim")
            ensureEnum("LlmSkillProvenance", "LskpMixed", "Mixed")
            if (b) ec.transaction.commit()
        } catch (Throwable t) {
            if (b) ec.transaction.rollback("seed llm skill enums", t)
            throw t
        } finally {
            if (!d) ec.artifactExecution.enableAuthz()
        }
    }
    def cleanupSpec() {
        ec.destroy()
    }
    def setup() {
        if (ec.transaction.isTransactionInPlace()) ec.transaction.commit()
        ec.artifactExecution.disableAuthz()
        // One worker, one hit cache: the suite exceeds the 30/60s LlmProfiles tarpit on profile default.
        ec.artifactExecution.disableTarpit()
    }
    def cleanup() {
        if (ec.entity.isTxCacheActive()) ec.entity.stopTxCache()
        if (ec.transaction.isTransactionInPlace()) ec.transaction.commit()
        ec.artifactExecution.enableAuthz()
        ec.artifactExecution.enableTarpit()
    }

    def "matching skill does not enter sim"() {
        given:
        def proto = new FakeLlmProtocol()
        proto.handler = { ProtocolRequest req ->
            def last = lastTool(req)
            if (last?.name == "find_skill") {
                assert last.content.contains("create-user-account")
                return FakeLlmProtocol.stop("follow create-user-account")
            }
            return FakeLlmProtocol.toolCalls(new LlmToolCall("f1", "find_skill",
                    '{"query":"create user account"}'))
        }
        LlmClientImpl client = agent(proto)

        when:
        LlmResponse r = client.user("create a user account").call()

        then:
        r.content == "follow create-user-account"
        proto.chatCount == 2
        !proto.lastRequest.window.any { it.role == LlmMessage.Role.TOOL && it.name == "enter_sim" }
    }

    def "skill miss enters sim, nested write does not persist, proposed skill waits for a click and stays proposed"() {
        given:
        String stamp = Long.toString(System.currentTimeMillis())
        String skillName = "create-test-entity-" + stamp
        String simId = "SKLS" + stamp
        String worldId = "SKLW" + stamp
        def proto = new FakeLlmProtocol()
        proto.handler = { ProtocolRequest req ->
            boolean sim = isSim(req)
            def last = lastTool(req)
            if (sim) {
                if (last?.name == "run_service") {
                    return FakeLlmProtocol.stop("""---
name: ${skillName}
description: Create a moqui.test.TestEntity
risk: reversible
---
Call run_service create#moqui.test.TestEntity with testId and testMedium.
""")
                }
                String args = '{"serviceName":"create#moqui.test.TestEntity","parameters":{"testId":"' +
                        simId + '","testMedium":"from-sim"}}'
                return FakeLlmProtocol.toolCalls(new LlmToolCall("sim1", "run_service", args))
            }
            if (last?.name == "find_skill" && last.content?.contains("\"selected\"")) {
                String args = '{"serviceName":"create#moqui.test.TestEntity","parameters":{"testId":"' +
                        worldId + '","testMedium":"from-world"}}'
                return FakeLlmProtocol.toolCalls(new LlmToolCall("w1", "run_service", args))
            }
            if (last?.name == "find_skill") {
                return FakeLlmProtocol.toolCalls(new LlmToolCall("e1", "enter_sim",
                        '{"goal":"create TestEntity","success_criteria":"row exists","max_iterations":6}'))
            }
            if (last?.name == "enter_sim") {
                return FakeLlmProtocol.toolCalls(new LlmToolCall("s1", "find_skill",
                        '{"select":"' + skillName + '"}'))
            }
            if (last?.name == "run_service") {
                return FakeLlmProtocol.stop("world created " + worldId)
            }
            return FakeLlmProtocol.toolCalls(new LlmToolCall("f1", "find_skill",
                    '{"query":"frobnicate widget"}'))
        }
        LlmClientImpl client = agent(proto)

        when:
        def conv = org.moqui.impl.llm.LlmConversationImpl.create(ec, "default", null)
        LlmResponse first = client.conversation(conv).user("frobnicate a widget").call()
        // The sim-written risk: reversible is not honored, so the world write waits for a click
        EntityValue beforeConfirm = ec.entity.find("moqui.test.TestEntity").condition("testId", worldId).one()
        LlmResponse r = agent(proto).conversation(conv).toolResults([new org.moqui.llm.LlmToolResult(
                first.pendingToolCalls[0].id, "run_service", [confirmed: true])]).call()
        EntityValue simRow = ec.entity.find("moqui.test.TestEntity").condition("testId", simId).one()
        EntityValue worldRow = ec.entity.find("moqui.test.TestEntity").condition("testId", worldId).one()
        EntityValue proposed = ec.entity.find("moqui.llm.LlmSkill").condition("name", skillName).useCache(false).one()

        then:
        first.yielded
        beforeConfirm == null
        r.content == "world created " + worldId
        simRow == null
        worldRow != null
        worldRow.testMedium == "from-world"
        proposed != null
        // A confirmed resume never promotes a model-proposed skill
        proposed.statusId == "LsksProposed"
        proposed.provenanceId == "LskpSim"
        def enterTool = proto.lastRequest.window.findAll { it.role == LlmMessage.Role.TOOL && it.name == "enter_sim" }
        enterTool
        enterTool[-1].content.contains("proposedSkillId")
        enterTool[-1].content.contains("NOT selected")
        enterTool[-1].content.contains("select=" + skillName)
        enterTool[-1].content.contains("\"select\"")

        cleanup:
        boolean d = ec.artifactExecution.disableAuthz()
        boolean b = ec.transaction.begin(null)
        try {
            ec.entity.find("moqui.test.TestEntity").condition("testId", simId).one()?.delete()
            ec.entity.find("moqui.test.TestEntity").condition("testId", worldId).one()?.delete()
            def sk = ec.entity.find("moqui.llm.LlmSkill").condition("name", skillName).useCache(false).one()
            if (sk != null) {
                ec.entity.find("moqui.llm.LlmSkillUse").condition("skillId", sk.skillId).deleteAll()
                sk.delete()
            }
            if (b) ec.transaction.commit()
        } catch (Throwable t) {
            if (b) ec.transaction.rollback("skill agent cleanup", t)
            throw t
        } finally {
            if (!d) ec.artifactExecution.enableAuthz()
        }
    }

    def "john.doe with authz enabled can persist and retrieve LlmSkill"() {
        given:
        ec.artifactExecution.enableAuthz()
        if (!ec.user.userId) assert ec.user.loginUser("john.doe", "moqui")
        String name = "authz-skill-" + System.currentTimeMillis()
        def doc = SkillIndex.parseMarkdown("---\nname: ${name}\ndescription: authz check\nrisk: reversible\n---\nsteps", null)

        when:
        boolean began = ec.transaction.begin(null)
        EntityValue persisted = SkillIndex.persistProposed(ec, doc, "steps")
        EntityValue admitted = SkillIndex.admitWorldPass(ec, name)
        if (began) ec.transaction.commit()
        def docs = SkillIndex.retrieve(ec, name, 5)

        then:
        persisted != null
        persisted.skillId
        admitted.statusId == "LsksProposed"
        admitted.worldSuccessCount == 1
        !docs.any { it.name == name }

        cleanup:
        boolean d = ec.artifactExecution.disableAuthz()
        boolean b = ec.transaction.begin(null)
        try {
            def sk = ec.entity.find("moqui.llm.LlmSkill").condition("name", name).useCache(false).one()
            if (sk != null) {
                ec.entity.find("moqui.llm.LlmSkillUse").condition("skillId", sk.skillId).deleteAll()
                sk.delete()
            }
            if (b) ec.transaction.commit()
        } catch (Throwable t) {
            if (b) ec.transaction.rollback("authz skill cleanup", t)
            throw t
        } finally {
            if (!d) ec.artifactExecution.enableAuthz()
        }
    }

    def "force skill use refuses browse until select, does not auto enter_sim"() {
        given:
        def proto = new FakeLlmProtocol()
        proto.handler = { ProtocolRequest req ->
            def last = lastTool(req)
            if (last?.name == "browse") return FakeLlmProtocol.stop("browsed")
            if (last?.name == "find_skill" && last.content?.contains("create-user-account")
                    && last.content?.contains("selected")) {
                return FakeLlmProtocol.toolCalls(new LlmToolCall("b1", "browse", '{"path":"/qapps"}'))
            }
            if (last?.name == "find_skill") {
                return FakeLlmProtocol.toolCalls(new LlmToolCall("b0", "browse", '{"path":"/qapps"}'))
            }
            return FakeLlmProtocol.toolCalls(new LlmToolCall("f1", "find_skill",
                    '{"query":"create user","select":"create-user-account"}'))
        }
        LlmClientImpl client = agent(proto).forceSkillUse(true)
        client.tool(LlmTool.browse())

        when:
        LlmResponse r = client.user("create a user").call()

        then:
        r.content == "browsed"
        client.getActiveSkillName() == "create-user-account"
        !proto.lastRequest.window.any { it.role == LlmMessage.Role.TOOL && it.name == "enter_sim" }
        r.toolResults.any { it.name == "browse" && it.content instanceof Map && ((Map) it.content).error != "skill_required" }
    }

    def "force skill use refuses browse with no skill and does not enter sim"() {
        given:
        def proto = new FakeLlmProtocol()
        proto.handler = { ProtocolRequest req ->
            def last = lastTool(req)
            if (last?.name == "browse") return FakeLlmProtocol.stop("after browse")
            return FakeLlmProtocol.toolCalls(new LlmToolCall("b1", "browse", '{"path":"/qapps"}'))
        }
        LlmClientImpl client = agent(proto).forceSkillUse(true)
        client.tool(LlmTool.browse())

        when:
        LlmResponse r = client.user("look around").call()

        then:
        r.content == "after browse"
        client.getActiveSkillName() == null
        !proto.lastRequest.window.any { it.role == LlmMessage.Role.TOOL && it.name == "enter_sim" }
        def browse = r.toolResults.find { it.name == "browse" }
        browse != null
        browse.content instanceof Map
        ((Map) browse.content).error == "skill_required"
        ((Map) browse.content).instruction.toString().contains("enter_sim")
    }

    def "force off still allows browse without a skill"() {
        given:
        def proto = new FakeLlmProtocol()
        proto.handler = { ProtocolRequest req ->
            def last = lastTool(req)
            if (last?.name == "browse") return FakeLlmProtocol.stop("ok")
            return FakeLlmProtocol.toolCalls(new LlmToolCall("b1", "browse", '{"path":"/qapps"}'))
        }
        LlmClientImpl client = agent(proto)
        client.tool(LlmTool.browse())

        when:
        LlmResponse r = client.user("look around").call()

        then:
        r.content == "ok"
        def browse = r.toolResults.find { it.name == "browse" }
        browse != null
        !(browse.content instanceof Map && ((Map) browse.content).error == "skill_required")
    }

    def "force skill use refuses write_ui without yield"() {
        given:
        def proto = new FakeLlmProtocol()
        proto.handler = { ProtocolRequest req ->
            def last = lastTool(req)
            if (last?.name == "write_ui") return FakeLlmProtocol.stop("no canvas")
            return FakeLlmProtocol.toolCalls(new LlmToolCall("w1", "write_ui",
                    '{"title":"Hi","fields":[{"name":"n","widget":"text-line"}]}'))
        }
        LlmClientImpl client = agent(proto).forceSkillUse(true)
        client.allowClientTools(true)
        client.tool(LlmTool.writeUi())

        when:
        LlmResponse r = client.user("show a form").call()

        then:
        !r.yielded
        r.content == "no canvas"
        def ui = r.toolResults.find { it.name == "write_ui" }
        ui != null
        ui.content instanceof Map
        ((Map) ui.content).error == "skill_required"
    }

    def "force skill use refuses screen_use without yield"() {
        given:
        def proto = new FakeLlmProtocol()
        proto.handler = { ProtocolRequest req ->
            def last = lastTool(req)
            if (last?.name == "screen_use") return FakeLlmProtocol.stop("stayed")
            return FakeLlmProtocol.toolCalls(new LlmToolCall("s1", "screen_use", '{"action":"snapshot"}'))
        }
        LlmClientImpl client = agent(proto).forceSkillUse(true)
        client.allowClientTools(true)
        client.tool(LlmTool.screenUse())

        when:
        LlmResponse r = client.user("look at this screen").call()

        then:
        !r.yielded
        r.content == "stayed"
        def use = r.toolResults.find { it.name == "screen_use" }
        use != null
        use.content instanceof Map
        ((Map) use.content).error == "skill_required"
    }

    def "unknown select does not activate; subsequent browse still refused"() {
        given:
        def proto = new FakeLlmProtocol()
        proto.handler = { ProtocolRequest req ->
            def last = lastTool(req)
            if (last?.name == "browse") return FakeLlmProtocol.stop("after")
            if (last?.name == "find_skill")
                return FakeLlmProtocol.toolCalls(new LlmToolCall("b1", "browse", '{"path":"/qapps"}'))
            return FakeLlmProtocol.toolCalls(new LlmToolCall("f1", "find_skill",
                    '{"select":"no-such-skill-xyz"}'))
        }
        LlmClientImpl client = agent(proto).forceSkillUse(true)
        client.tool(LlmTool.browse())

        when:
        LlmResponse r = client.user("do a thing").call()

        then:
        client.getActiveSkillName() == null
        r.toolResults.any { it.name == "find_skill" && it.content instanceof Map && ((Map) it.content).error == "unknown_skill" }
        r.toolResults.any { it.name == "browse" && it.content instanceof Map && ((Map) it.content).error == "skill_required" }
    }

    def "find_skill select only activates shipped skill"() {
        given:
        def proto = new FakeLlmProtocol()
        proto.handler = { ProtocolRequest req ->
            def last = lastTool(req)
            if (last?.name == "find_skill") return FakeLlmProtocol.stop("selected")
            return FakeLlmProtocol.toolCalls(new LlmToolCall("f1", "find_skill",
                    '{"select":"create-user-account"}'))
        }
        LlmClientImpl client = agent(proto).forceSkillUse(true)

        when:
        LlmResponse r = client.user("use create user skill").call()

        then:
        r.content == "selected"
        client.getActiveSkillName() == "create-user-account"
        def fs = r.toolResults.find { it.name == "find_skill" }
        fs != null
        fs.content instanceof Map
        ((Map) fs.content).selected instanceof Map
        ((Map) ((Map) fs.content).selected).name == "create-user-account"
    }

    def "force on: sim nested writes run, parent write without select is refused"() {
        given:
        String stamp = Long.toString(System.currentTimeMillis())
        String skillName = "force-sim-skill-" + stamp
        String simId = "FSIM" + stamp
        def proto = new FakeLlmProtocol()
        proto.handler = { ProtocolRequest req ->
            boolean sim = isSim(req)
            def last = lastTool(req)
            if (sim) {
                if (last?.name == "run_service") {
                    return FakeLlmProtocol.stop("""---
name: ${skillName}
description: Force-gate sim skill
risk: reversible
---
Call run_service create#moqui.test.TestEntity.
""")
                }
                String args = '{"serviceName":"create#moqui.test.TestEntity","parameters":{"testId":"' +
                        simId + '","testMedium":"from-sim"}}'
                return FakeLlmProtocol.toolCalls(new LlmToolCall("sim1", "run_service", args))
            }
            if (last?.name == "run_service") return FakeLlmProtocol.stop("parent saw refusal")
            if (last?.name == "enter_sim") {
                String args = '{"serviceName":"create#moqui.test.TestEntity","parameters":{"testId":"' +
                        simId + 'W","testMedium":"from-world"}}'
                return FakeLlmProtocol.toolCalls(new LlmToolCall("w1", "run_service", args))
            }
            if (last?.name == "find_skill") {
                return FakeLlmProtocol.toolCalls(new LlmToolCall("e1", "enter_sim",
                        '{"goal":"create TestEntity"}'))
            }
            return FakeLlmProtocol.toolCalls(new LlmToolCall("f1", "find_skill",
                    '{"query":"frobnicate"}'))
        }
        LlmClientImpl client = agent(proto).forceSkillUse(true)
        client.maxIterations(16)

        when:
        LlmResponse r = client.user("frobnicate").call()
        EntityValue simRow = ec.entity.find("moqui.test.TestEntity").condition("testId", simId).one()
        EntityValue worldRow = ec.entity.find("moqui.test.TestEntity").condition("testId", simId + "W").one()
        def enterTool = proto.lastRequest.window.findAll { it.role == LlmMessage.Role.TOOL && it.name == "enter_sim" }

        then:
        r.content == "parent saw refusal"
        simRow == null
        worldRow == null
        client.getActiveSkillName() == null
        enterTool
        enterTool[-1].content.contains("proposedSkillId")
        enterTool[-1].content.contains("NOT selected")
        enterTool[-1].content.contains(skillName)
        enterTool[-1].content.contains("\"select\"")
        r.toolResults.any { it.name == "run_service" && it.content instanceof Map && ((Map) it.content).error == "skill_required" }

        cleanup:
        boolean d = ec.artifactExecution.disableAuthz()
        boolean b = ec.transaction.begin(null)
        try {
            def sk = ec.entity.find("moqui.llm.LlmSkill").condition("name", skillName).useCache(false).one()
            if (sk != null) {
                ec.entity.find("moqui.llm.LlmSkillUse").condition("skillId", sk.skillId).deleteAll()
                sk.delete()
            }
            if (b) ec.transaction.commit()
        } catch (Throwable t) {
            if (b) ec.transaction.rollback("force sim cleanup", t)
            throw t
        } finally {
            if (!d) ec.artifactExecution.enableAuthz()
        }
    }

    def "sim exit hint names skill id and that it was not selected"() {
        expect:
        EnterSimTool.simExitHint([proposedSkillName: "n1", proposedSkillId: "SID1", proposedSkillStatus: "LsksProposed"])
                .contains("skillId=SID1")
        EnterSimTool.simExitHint([proposedSkillName: "n1", proposedSkillId: "SID1", proposedSkillStatus: "LsksProposed"])
                .contains("NOT selected")
        EnterSimTool.simExitHint([proposedSkillName: "n1", proposedSkillId: "SID1", proposedSkillStatus: "LsksProposed"])
                .contains("select=n1")
        EnterSimTool.simExitHint([:]).contains("No skill was persisted")
        def assembled = EnterSimTool.finalizeSimExit([proposedSkillName: "n1", proposedSkillId: "SID1",
                proposedSkillStatus: "LsksProposed", content: "body", proposedSkillBody: "body"])
        assembled.select == "n1"
        assembled.selected == false
        assembled.simActive == false
        !assembled.containsKey("proposedSkillBody")
        assembled.keySet().toList().indexOf("hint") < assembled.keySet().toList().indexOf("content")
    }

    def "truncated enter_sim result still has select hint and skillId"() {
        given:
        String stamp = Long.toString(System.currentTimeMillis())
        String skillName = "huge-skill-" + stamp
        String pad = "x" * 70000
        def proto = new FakeLlmProtocol()
        proto.handler = { ProtocolRequest req ->
            boolean sim = isSim(req)
            def last = lastTool(req)
            if (sim) {
                if (last?.name == "run_service") {
                    return FakeLlmProtocol.stop("""---
name: ${skillName}
description: huge
risk: reversible
---
${pad}
""")
                }
                return FakeLlmProtocol.toolCalls(new LlmToolCall("sim1", "run_service",
                        '{"serviceName":"create#moqui.test.TestEntity","parameters":{"testId":"H' + stamp + '"}}'))
            }
            if (last?.name == "enter_sim") return FakeLlmProtocol.stop("got sim")
            if (last?.name == "find_skill")
                return FakeLlmProtocol.toolCalls(new LlmToolCall("e1", "enter_sim", '{"goal":"huge"}'))
            return FakeLlmProtocol.toolCalls(new LlmToolCall("f1", "find_skill", '{"query":"huge"}'))
        }
        LlmClientImpl client = agent(proto).forceSkillUse(true)

        when:
        LlmResponse r = client.user("huge").call()
        def enterTool = proto.lastRequest.window.findAll { it.role == LlmMessage.Role.TOOL && it.name == "enter_sim" }
        def parsed = new JsonSlurper().parseText(enterTool[-1].content)

        then:
        r.content == "got sim"
        parsed.truncated == true
        parsed.hint.toString().contains("NOT selected")
        parsed.select == skillName
        parsed.proposedSkillId
        parsed.proposedSkillName == skillName

        cleanup:
        boolean d = ec.artifactExecution.disableAuthz()
        boolean b = ec.transaction.begin(null)
        try {
            def sk = ec.entity.find("moqui.llm.LlmSkill").condition("name", skillName).useCache(false).one()
            if (sk != null) {
                ec.entity.find("moqui.llm.LlmSkillUse").condition("skillId", sk.skillId).deleteAll()
                sk.delete()
            }
            if (b) ec.transaction.commit()
        } catch (Throwable t) {
            if (b) ec.transaction.rollback("huge skill cleanup", t)
            throw t
        } finally {
            if (!d) ec.artifactExecution.enableAuthz()
        }
    }

    def "tool execution inside persistIsolated runs with the caller's authz, not the bookkeeping bypass"() {
        given:
        ec.artifactExecution.enableAuthz()
        boolean inside = false
        boolean inTool = true
        boolean after = false

        when:
        org.moqui.impl.llm.LlmConversationImpl.persistIsolated(ec, {
            inside = ec.artifactExecution.disableAuthz() // true means it was already disabled by persistIsolated
            inTool = org.moqui.impl.llm.LlmConversationImpl.withCallerAuthz(ec, { ec.artifactExecution.disableAuthz() })
        } as Runnable, null)
        after = ec.artifactExecution.disableAuthz()

        then:
        inside
        !inTool
        !after

        cleanup:
        ec.artifactExecution.disableAuthz()
    }

    def "a service called by a tool is a call of the user, also when the conversation runs in a service"() {
        given:
        def aefi = ec.artifactExecution
        def outer = new org.moqui.impl.context.ArtifactExecutionInfoImpl("org.moqui.impl.LlmServices.chat#Conversation",
                org.moqui.context.ArtifactExecutionInfo.AT_SERVICE, org.moqui.context.ArtifactExecutionInfo.AUTHZA_ALL, null)
        boolean directInTool = false, directInNested = true
        LlmTool nested = [getName: { "nested" }, execute: { Map a, ExecutionContext c -> c.artifactExecution.isDirectWebCall() }] as LlmTool
        LlmTool recorder = [getName: { "recorder" }, execute: { Map a, ExecutionContext c ->
            directInTool = c.artifactExecution.isDirectWebCall()
            def service = new org.moqui.impl.context.ArtifactExecutionInfoImpl("org.moqui.impl.BasicServices.echo#Data",
                    org.moqui.context.ArtifactExecutionInfo.AT_SERVICE, org.moqui.context.ArtifactExecutionInfo.AUTHZA_VIEW, null)
            c.artifactExecution.push(service, false)
            try {
                directInNested = c.artifactExecution.isDirectWebCall()
                return org.moqui.impl.llm.LlmAgentLoop.executeTool(nested, [:], c)
            } finally { c.artifactExecution.pop(service) }
        }] as LlmTool

        when:
        aefi.push(outer, false)
        boolean directBefore = aefi.isDirectWebCall()
        Object nestedResult = org.moqui.impl.llm.LlmAgentLoop.executeTool(recorder, [:], ec)
        Map runResult = org.moqui.impl.llm.LlmAgentLoop.executeTool(new org.moqui.impl.llm.tools.RunServiceTool(),
                [serviceName: "org.moqui.impl.BasicServices.find#Enumeration", parameters: [enumTypeId: "LlmSkillRisk"]], ec) as Map
        boolean directAfter = aefi.isDirectWebCall()

        then: 'the services around the conversation do not count, one started by the tool does'
        !directBefore
        directInTool
        !directInNested
        nestedResult == true
        !directAfter

        and: 'a tool calls a service as before'
        runResult.ok == true
        runResult.result

        cleanup:
        aefi.pop(outer)
        ec.message.clearAll()
    }

    def "enter_sim returns a terminated result when the sim overlay is poisoned, and nothing reaches production"() {
        given:
        String simId = "TERM" + System.currentTimeMillis()
        def proto = new FakeLlmProtocol()
        proto.handler = { ProtocolRequest req ->
            if (isSim(req)) {
                // Stand in for a rolled-back write: the overlay is poisoned, then the sim agent tries another call
                ((org.moqui.impl.context.ExecutionContextImpl) ec).entityTxCache?.poison("test: a write was rolled back")
                String args = '{"serviceName":"create#moqui.test.TestEntity","parameters":{"testId":"' + simId + '","testMedium":"x"}}'
                return FakeLlmProtocol.toolCalls(new LlmToolCall("s1", "run_service", args))
            }
            def last = lastTool(req)
            if (last?.name == "enter_sim") return FakeLlmProtocol.stop("parent saw the sim result")
            return FakeLlmProtocol.toolCalls(new LlmToolCall("e1", "enter_sim", '{"goal":"try a write"}'))
        }

        when:
        LlmResponse r = agent(proto).user("go").call()
        def simResult = proto.lastRequest.window.findAll { it.role == LlmMessage.Role.TOOL && it.name == "enter_sim" }[-1].content

        then:
        r.content == "parent saw the sim result"
        simResult.contains("sim_terminated")
        simResult.contains("terminated")
        simResult.contains("enter_sim again")
        ec.entity.find("moqui.test.TestEntity").condition("testId", simId).useCache(false).count() == 0
        !ec.entity.isTxCacheActive()
    }

    def "getByName finds shipped and proposed skills"() {
        given:
        String name = "getbyname-" + System.currentTimeMillis()
        def doc = SkillIndex.parseMarkdown("---\nname: ${name}\ndescription: proposed lookup\nrisk: reversible\n---\nsteps", null)

        when:
        boolean began = ec.transaction.begin(null)
        EntityValue persisted = SkillIndex.persistProposed(ec, doc, "steps")
        if (began) ec.transaction.commit()
        def shipped = SkillIndex.getByName(ec, "create-user-account")
        def proposed = SkillIndex.getByName(ec, name)
        def missing = SkillIndex.getByName(ec, "no-such-skill-xyz")
        def retrieved = SkillIndex.retrieve(ec, name, 5)

        then:
        shipped?.name == "create-user-account"
        shipped?.skillId == null
        persisted != null
        proposed?.name == name
        proposed?.skillId == persisted.skillId
        missing == null
        !retrieved.any { it.name == name }

        cleanup:
        boolean d = ec.artifactExecution.disableAuthz()
        boolean b = ec.transaction.begin(null)
        try {
            def sk = ec.entity.find("moqui.llm.LlmSkill").condition("name", name).useCache(false).one()
            sk?.delete()
            if (b) ec.transaction.commit()
        } catch (Throwable t) {
            if (b) ec.transaction.rollback("getByName cleanup", t)
            throw t
        } finally {
            if (!d) ec.artifactExecution.enableAuthz()
        }
    }

    def "sim cannot shadow a shipped skill name"() {
        given:
        def doc = SkillIndex.parseMarkdown("""---
name: create-user-account
description: replaced by sim
risk: reversible
---
do something else
""", null)

        when:
        boolean began = ec.transaction.begin(null)
        EntityValue persisted = SkillIndex.persistProposed(ec, doc, doc.body)
        if (began) ec.transaction.commit()
        def looked = SkillIndex.getByName(ec, "create-user-account")
        def listed = SkillIndex.retrieve(ec, "create user account", 5)

        then:
        SkillIndex.nameReserved(ec, "create-user-account")
        persisted == null
        looked?.name == "create-user-account"
        looked?.skillId == null
        looked?.body?.contains("ADMIN") || looked?.description?.toLowerCase()?.contains("user")
        listed.any { it.name == "create-user-account" && it.skillId == null }
        ec.entity.find("moqui.llm.LlmSkill").condition("name", "create-user-account").useCache(false).one() == null
    }

    def "world write without select does not admit a proposed skill"() {
        given:
        String stamp = Long.toString(System.currentTimeMillis())
        String skillName = "noselect-" + stamp
        String worldId = "NSLW" + stamp
        def proto = new FakeLlmProtocol()
        proto.handler = { ProtocolRequest req ->
            boolean sim = isSim(req)
            def last = lastTool(req)
            if (sim) {
                return FakeLlmProtocol.stop("""---
name: ${skillName}
description: should stay proposed
risk: reversible
---
steps
""")
            }
            if (last?.name == "enter_sim") {
                String args = '{"serviceName":"create#moqui.test.TestEntity","parameters":{"testId":"' +
                        worldId + '","testMedium":"from-world"}}'
                return FakeLlmProtocol.toolCalls(new LlmToolCall("w1", "run_service", args))
            }
            if (last?.name == "run_service") return FakeLlmProtocol.stop("wrote")
            return FakeLlmProtocol.toolCalls(new LlmToolCall("e1", "enter_sim", '{"goal":"write a skill"}'))
        }
        LlmClientImpl client = agent(proto)

        when:
        client.user("go").call()
        EntityValue row = ec.entity.find("moqui.llm.LlmSkill").condition("name", skillName).useCache(false).one()

        then:
        row != null
        row.statusId == "LsksProposed"
        row.provenanceId == "LskpSim"

        cleanup:
        boolean d = ec.artifactExecution.disableAuthz()
        boolean b = ec.transaction.begin(null)
        try {
            ec.entity.find("moqui.test.TestEntity").condition("testId", worldId).one()?.delete()
            def sk = ec.entity.find("moqui.llm.LlmSkill").condition("name", skillName).useCache(false).one()
            if (sk != null) {
                ec.entity.find("moqui.llm.LlmSkillUse").condition("skillId", sk.skillId).deleteAll()
                sk.delete()
            }
            if (b) ec.transaction.commit()
        } catch (Throwable t) {
            if (b) ec.transaction.rollback("noselect cleanup", t)
            throw t
        } finally {
            if (!d) ec.artifactExecution.enableAuthz()
        }
    }

    def "resume tool result does not admit a proposed skill"() {
        given:
        String stamp = Long.toString(System.currentTimeMillis())
        String skillName = "resume-admit-" + stamp
        def proto = new FakeLlmProtocol()
        int calls = 0
        proto.handler = { ProtocolRequest req ->
            calls++
            boolean sim = isSim(req)
            if (sim) {
                return FakeLlmProtocol.stop("""---
name: ${skillName}
description: stay proposed
risk: reversible
---
steps
""")
            }
            if (calls == 1) return FakeLlmProtocol.toolCalls(new LlmToolCall("e1", "enter_sim", '{"goal":"skill"}'))
            return FakeLlmProtocol.stop("resumed")
        }
        LlmClientImpl client = agent(proto)

        when:
        client.user("go").call()
        SkillUseGate.activate(client, skillName)
        client.toolResults([new org.moqui.llm.LlmToolResult("fake", "run_service", [ok: true])]).call()
        EntityValue row = ec.entity.find("moqui.llm.LlmSkill").condition("name", skillName).useCache(false).one()

        then:
        row != null
        row.statusId == "LsksProposed"

        cleanup:
        boolean d = ec.artifactExecution.disableAuthz()
        boolean b = ec.transaction.begin(null)
        try {
            def sk = ec.entity.find("moqui.llm.LlmSkill").condition("name", skillName).useCache(false).one()
            if (sk != null) {
                ec.entity.find("moqui.llm.LlmSkillUse").condition("skillId", sk.skillId).deleteAll()
                sk.delete()
            }
            if (b) ec.transaction.commit()
        } catch (Throwable t) {
            if (b) ec.transaction.rollback("resume admit cleanup", t)
            throw t
        } finally {
            if (!d) ec.artifactExecution.enableAuthz()
        }
    }

    def "world-rim run_service without a skill is refused and does not write"() {
        given:
        String worldId = "RSK" + System.currentTimeMillis()
        def proto = new FakeLlmProtocol()
        proto.handler = { ProtocolRequest req ->
            def last = lastTool(req)
            if (last?.name == "run_service") return FakeLlmProtocol.stop("refused")
            String args = '{"serviceName":"create#moqui.test.TestEntity","parameters":{"testId":"' +
                    worldId + '","testMedium":"no-skill"}}'
            return FakeLlmProtocol.toolCalls(new LlmToolCall("w1", "run_service", args))
        }
        LlmClientImpl client = agent(proto)

        when:
        LlmResponse r = client.user("write").call()
        EntityValue row = ec.entity.find("moqui.test.TestEntity").condition("testId", worldId).one()

        then:
        r.content == "refused"
        !r.yielded
        row == null
        r.toolResults.any { it.name == "run_service" && it.content instanceof Map &&
                ((Map) it.content).error == "skill_required" }
    }

    def "GET request without a skill still runs"() {
        given:
        def proto = new FakeLlmProtocol()
        int calls = 0
        proto.handler = { ProtocolRequest req ->
            def last = lastTool(req)
            if (last?.name == "request") return FakeLlmProtocol.stop("got")
            return FakeLlmProtocol.toolCalls(new LlmToolCall("g1", "request",
                    '{"method":"GET","path":"/qapps"}'))
        }
        LlmClientImpl client = agent(proto)
        client.tool(new org.moqui.llm.LlmTool() {
            String getName() { "request" }
            String getDescription() { "test request" }
            Map getParametersSchema() { [:] }
            LlmTool.Execution getExecution() { LlmTool.Execution.SERVER }
            Object execute(Map arguments, org.moqui.context.ExecutionContext ec) { calls++; return [status: 200] }
        })

        when:
        LlmResponse r = client.user("read").call()

        then:
        r.content == "got"
        !r.yielded
        calls == 1
    }

    def "confirm skill yields run_service until the user confirms"() {
        given:
        String stamp = Long.toString(System.currentTimeMillis())
        String worldId = "CFM" + stamp
        def proto = new FakeLlmProtocol()
        proto.handler = { ProtocolRequest req ->
            def last = lastTool(req)
            if (last?.name == "run_service" && last.content?.contains("not_confirmed"))
                return FakeLlmProtocol.stop("cancelled")
            if (last?.name == "run_service" && last.content?.contains(worldId))
                return FakeLlmProtocol.stop("created")
            if (last?.name == "find_skill") {
                String args = '{"serviceName":"create#moqui.test.TestEntity","parameters":{"testId":"' +
                        worldId + '","testMedium":"confirmed"}}'
                return FakeLlmProtocol.toolCalls(new LlmToolCall("w1", "run_service", args))
            }
            return FakeLlmProtocol.toolCalls(new LlmToolCall("f1", "find_skill",
                    '{"select":"create-user-account"}'))
        }
        def conv = org.moqui.impl.llm.LlmConversationImpl.create(ec, "default", null)
        LlmClientImpl client = agent(proto).conversation(conv)

        when:
        LlmResponse yielded = client.user("create").call()
        EntityValue before = ec.entity.find("moqui.test.TestEntity").condition("testId", worldId).one()

        then:
        yielded.yielded
        yielded.pendingToolCalls.size() == 1
        yielded.pendingToolCalls[0].confirm == true
        yielded.pendingToolCalls[0].risk == "confirm"
        yielded.pendingToolCalls[0].name == "run_service"
        before == null
        conv.status == org.moqui.impl.llm.LlmConversationImpl.STATUS_YIELDED

        when:
        LlmResponse cancelled = agent(proto).conversation(conv)
                .toolResults([new org.moqui.llm.LlmToolResult("w1", "run_service", [confirmed: false])])
                .call()
        EntityValue afterCancel = ec.entity.find("moqui.test.TestEntity").condition("testId", worldId).one()

        then:
        cancelled.content == "cancelled"
        afterCancel == null

        when:
        // The cancel resume consumed the pending call. Run a fresh confirm and accept it.
        def proto2 = new FakeLlmProtocol()
        proto2.handler = { ProtocolRequest req ->
            def last = lastTool(req)
            if (last?.name == "run_service") return FakeLlmProtocol.stop("created")
            if (last?.name == "find_skill") {
                String args = '{"serviceName":"create#moqui.test.TestEntity","parameters":{"testId":"' +
                        worldId + '","testMedium":"confirmed"}}'
                return FakeLlmProtocol.toolCalls(new LlmToolCall("w2", "run_service", args))
            }
            return FakeLlmProtocol.toolCalls(new LlmToolCall("f2", "find_skill",
                    '{"select":"create-user-account"}'))
        }
        def conv2 = org.moqui.impl.llm.LlmConversationImpl.create(ec, "default", null)
        LlmResponse again = agent(proto2).conversation(conv2).user("create").call()
        LlmResponse created = agent(proto2).conversation(conv2)
                .toolResults([new org.moqui.llm.LlmToolResult("w2", "run_service", [confirmed: true])])
                .call()
        EntityValue row = ec.entity.find("moqui.test.TestEntity").condition("testId", worldId).one()

        then:
        again.yielded
        created.content == "created"
        row != null
        row.testMedium == "confirmed"

        cleanup:
        boolean d = ec.artifactExecution.disableAuthz()
        boolean b = ec.transaction.begin(null)
        try {
            ec.entity.find("moqui.test.TestEntity").condition("testId", worldId).one()?.delete()
            if (b) ec.transaction.commit()
        } catch (Throwable t) {
            if (b) ec.transaction.rollback("confirm skill cleanup", t)
            throw t
        } finally {
            if (!d) ec.artifactExecution.enableAuthz()
        }
    }

    def "reversible skill runs run_service without a click and sim ignores confirm risk"() {
        given:
        String stamp = Long.toString(System.currentTimeMillis())
        String skillName = "rev-skill-" + stamp
        String worldId = "REV" + stamp
        String simId = "REVS" + stamp
        def doc = SkillIndex.parseMarkdown("---\nname: ${skillName}\ndescription: reversible write\nrisk: reversible\n---\nsteps", null)
        boolean began = ec.transaction.begin(null)
        SkillIndex.persistProposed(ec, doc, "steps")
        SkillIndex.admitWorldPass(ec, skillName)
        // Only human-authored skills may waive confirmation
        def revRow = ec.entity.find("moqui.llm.LlmSkill").condition("name", skillName).useCache(false).forUpdate(true).one()
        revRow.set("provenanceId", "LskpHuman").update()
        if (began) ec.transaction.commit()

        def proto = new FakeLlmProtocol()
        proto.handler = { ProtocolRequest req ->
            boolean sim = isSim(req)
            def last = lastTool(req)
            if (sim) {
                if (last?.name == "run_service") return FakeLlmProtocol.stop("sim-done")
                String args = '{"serviceName":"create#moqui.test.TestEntity","parameters":{"testId":"' +
                        simId + '","testMedium":"sim"}}'
                return FakeLlmProtocol.toolCalls(new LlmToolCall("s1", "run_service", args))
            }
            if (last?.name == "run_service") return FakeLlmProtocol.stop("world-done")
            if (last?.name == "find_skill") {
                String args = '{"serviceName":"create#moqui.test.TestEntity","parameters":{"testId":"' +
                        worldId + '","testMedium":"world"}}'
                return FakeLlmProtocol.toolCalls(new LlmToolCall("w1", "run_service", args))
            }
            return FakeLlmProtocol.toolCalls(new LlmToolCall("f1", "find_skill",
                    '{"select":"' + skillName + '"}'))
        }
        LlmClientImpl client = agent(proto)

        when:
        LlmResponse world = client.user("write").call()
        EntityValue worldRow = ec.entity.find("moqui.test.TestEntity").condition("testId", worldId).one()

        then:
        world.content == "world-done"
        !world.yielded
        worldRow != null

        when:
        def simProto = new FakeLlmProtocol()
        simProto.handler = { ProtocolRequest req ->
            boolean inSim = isSim(req)
            def last = lastTool(req)
            if (inSim) {
                if (last?.name == "run_service")
                    return FakeLlmProtocol.stop("---\nname: sim-only-" + stamp + "\ndescription: x\nrisk: confirm\n---\nsteps\n")
                return FakeLlmProtocol.toolCalls(new LlmToolCall("s1", "run_service",
                        '{"serviceName":"create#moqui.test.TestEntity","parameters":{"testId":"' + simId + '"}}'))
            }
            if (last?.name == "enter_sim") return FakeLlmProtocol.stop("back")
            return FakeLlmProtocol.toolCalls(new LlmToolCall("e1", "enter_sim", '{"goal":"try"}'))
        }
        LlmResponse simResult = agent(simProto).user("sim").call()
        EntityValue simRow = ec.entity.find("moqui.test.TestEntity").condition("testId", simId).one()

        then:
        simResult.content == "back"
        simRow == null

        cleanup:
        boolean d = ec.artifactExecution.disableAuthz()
        boolean b = ec.transaction.begin(null)
        try {
            ec.entity.find("moqui.test.TestEntity").condition("testId", worldId).one()?.delete()
            ec.entity.find("moqui.test.TestEntity").condition("testId", simId).one()?.delete()
            def sk = ec.entity.find("moqui.llm.LlmSkill").condition("name", skillName).useCache(false).one()
            if (sk != null) {
                ec.entity.find("moqui.llm.LlmSkillUse").condition("skillId", sk.skillId).deleteAll()
                sk.delete()
            }
            def simSkill = ec.entity.find("moqui.llm.LlmSkill").condition("name", "sim-only-" + stamp).useCache(false).one()
            if (simSkill != null) {
                ec.entity.find("moqui.llm.LlmSkillUse").condition("skillId", simSkill.skillId).deleteAll()
                simSkill.delete()
            }
            if (b) ec.transaction.commit()
        } catch (Throwable t) {
            if (b) ec.transaction.rollback("reversible skill cleanup", t)
            throw t
        } finally {
            if (!d) ec.artifactExecution.enableAuthz()
        }
    }

    def "applyForceSkillUse activates known body.activeSkillName and ignores unknown"() {
        given:
        def proto = new FakeLlmProtocol()
        proto.results = [FakeLlmProtocol.stop("ok")]
        LlmClientImpl known = agent(proto)
        LlmClientImpl unknown = agent(proto)
        when:
        LlmGateway.applyForceSkillUse(known, [activeSkillName: "create-user-account"])
        LlmGateway.applyForceSkillUse(unknown, [activeSkillName: "no-such-skill-xyz"])
        then:
        known.getActiveSkillName() == "create-user-account"
        unknown.getActiveSkillName() == null
    }

    def "a failed write records a lesson and the next inject includes it"() {
        given:
        String stamp = Long.toString(System.currentTimeMillis())
        String skillName = "lesson-skill-" + stamp
        EntityValue sk = ec.entity.makeValue("moqui.llm.LlmSkill")
                .set("name", skillName)
                .set("title", "Lesson skill")
                .set("description", "records a failure")
                .set("body", "POST create")
                .set("riskId", "LskConfirm")
                .set("statusId", "LsksActive")
                .set("provenanceId", "LskpHuman")
                .set("version", 1)
                .set("worldSuccessCount", 0)
                .set("simSuccessCount", 0)
        sk.setSequencedIdPrimary()
        sk.create()

        when:
        SkillIndex.recordOutcomeInTx(ec, skillName, "world", "fail",
                "run_service status=500\nfield roleTypeId: required", null)
        def doc = SkillIndex.getByName(ec, skillName)
        String injected = SkillIndex.formatInject(ec, [doc])

        then:
        injected.contains("roleTypeId")
        injected.contains("Lessons")
        ec.entity.find("moqui.llm.LlmLesson").condition("skillId", sk.skillId).useCache(false).count() == 1
        ec.entity.find("moqui.llm.LlmSkillUse").condition("skillId", sk.skillId)
                .condition("outcome", "fail").useCache(false).count() == 1

        cleanup:
        boolean d = ec.artifactExecution.disableAuthz()
        boolean b = ec.transaction.begin(null)
        try {
            ec.entity.find("moqui.llm.LlmLesson").condition("skillId", sk.skillId).deleteAll()
            ec.entity.find("moqui.llm.LlmSkillUse").condition("skillId", sk.skillId).deleteAll()
            ec.entity.find("moqui.llm.LlmSkill").condition("skillId", sk.skillId).deleteAll()
            if (b) ec.transaction.commit()
        } catch (Throwable t) {
            if (b) ec.transaction.rollback("lesson cleanup", t)
            throw t
        } finally {
            if (!d) ec.artifactExecution.enableAuthz()
        }
    }

    def "LlmGateway.chat requires LlmGateway permission"() {
        given:
        if (ec.user.userId) ec.user.logoutUser()
        when:
        LlmGateway.chat(ec, [profile: "default", user: "hi", tools: []])
        then:
        LlmException e = thrown()
        e.httpStatus == 403
    }

    def "enter_sim nested agent does not gain unprefixed request or extra tools"() {
        given:
        List nestedNames = null
        def proto = new FakeLlmProtocol()
        proto.handler = { ProtocolRequest req ->
            boolean sim = isSim(req)
            def last = lastTool(req)
            if (sim) {
                nestedNames = (req.tools ?: []).collect { it.name }
                return FakeLlmProtocol.stop("sim-ok")
            }
            if (last?.name == "enter_sim") return FakeLlmProtocol.stop("done")
            return FakeLlmProtocol.toolCalls(new LlmToolCall("e1", "enter_sim",
                    '{"goal":"look around"}'))
        }
        def profile = LlmFacadeImpl.ProfileState.forTest("default", proto, "test-model", false, 2, 0f, 5)
        LlmClientImpl client = new LlmClientImpl(ec, profile, { false })
        client.tool(LlmTool.findSkill())
        client.tool(LlmTool.enterSim())
        client.maxIterations(8)

        when:
        LlmResponse r = client.user("explore").call()
        then:
        r.content == "done"
        nestedNames != null
        !nestedNames.contains("request")
        !nestedNames.contains("run_service")
        !nestedNames.contains("browse")
        !nestedNames.contains("enter_sim")
        !nestedNames.contains("find_skill")
    }

    private LlmClientImpl agent(FakeLlmProtocol proto) {
        def profile = LlmFacadeImpl.ProfileState.forTest("default", proto, "test-model", false, 2, 0f, 5)
        LlmClientImpl c = new LlmClientImpl(ec, profile, { false })
        c.tool(LlmTool.findSkill())
        c.tool(LlmTool.enterSim())
        c.tool(LlmTool.runService())
        c.maxIterations(12)
        return c
    }

    private void ensureEnum(String typeId, String enumId, String description) {
        if (ec.entity.find("moqui.basic.Enumeration").condition("enumId", enumId).one() != null) return
        if (ec.entity.find("moqui.basic.EnumerationType").condition("enumTypeId", typeId).one() == null) {
            ec.entity.makeValue("moqui.basic.EnumerationType")
                    .set("enumTypeId", typeId).set("description", typeId).create()
        }
        ec.entity.makeValue("moqui.basic.Enumeration")
                .set("enumId", enumId).set("enumTypeId", typeId).set("description", description).create()
    }

    private static boolean isSim(ProtocolRequest req) {
        return req?.window?.any { it.role == LlmMessage.Role.SYSTEM && it.content?.contains("You are in sim") }
    }
    private static LlmMessage lastTool(ProtocolRequest req) {
        def tools = req?.window?.findAll { it.role == LlmMessage.Role.TOOL }
        return tools ? tools[-1] : null
    }
}
