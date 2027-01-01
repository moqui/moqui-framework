/*
 * This software is in the public domain under CC0 1.0 Universal plus a
 * Grant of Patent License.
 */
import jakarta.servlet.http.HttpServletRequest
import org.moqui.Moqui
import org.moqui.context.ExecutionContext
import org.moqui.context.WebFacade
import org.moqui.impl.screen.WebFacadeStub
import org.moqui.resource.ResourceReference
import org.moqui.util.WebUtilities
import spock.lang.Shared
import spock.lang.Specification
import spock.lang.Unroll

/** Behavior of fixes in the facades: wiki and DbResource versions, numbers from API clients, MIME types, plain file names, data load. */
class FacadeFixTests extends Specification {
    @Shared ExecutionContext ec

    def setupSpec() {
        ec = Moqui.getExecutionContext()
        SecurityTestSupport.ensureUsers(ec)
    }
    def cleanupSpec() { SecurityTestSupport.logout(ec); ec.destroy() }
    def setup() { SecurityTestSupport.logout(ec); ec.message.clearAll() }
    def cleanup() { ec.message.clearAll(); SecurityTestSupport.logout(ec) }

    def "a saved top-level wiki page is not moved, and its version is returned"() {
        given:
        SecurityTestSupport.login(ec, "john.doe", "moqui")
        String space = "Spc" + (System.currentTimeMillis() % 100000)
        ec.service.sync().name("org.moqui.impl.WikiServices.create#WikiSpace").disableAuthz()
                .parameters([wikiSpaceId: space, description: 'Test']).call()

        when: 'an html page is saved again without its type'
        def save = { Map more -> ec.service.sync().name("org.moqui.impl.WikiServices.update#WikiPage").disableAuthz()
                .parameters([wikiSpaceId: space, pageName: 'Top'] + more).call() }
        Map first = save([wikiType: 'html', pageText: '<p>one</p>'])
        Map second = save([pageText: '<p>two</p>'])
        ResourceReference root = ec.resource.getLocationReference("dbresource://WikiSpace/${space}")

        then:
        !ec.message.hasError()
        root.getDirectoryEntries()*.fileName == ['Top.html']
        first.versionName == '01'
        second.versionName == '02'
    }

    def "a DbResource file has its current text and both versions"() {
        given:
        ResourceReference ref = ec.resource.getLocationReference("dbresource://FacadeFixTests/${System.currentTimeMillis()}.txt")

        when:
        SecurityTestSupport.withAuthzDisabled(ec) { ref.putText('one'); ref.putText('two') }

        then:
        ref.getText() == 'two'
        ref.getText('01') == 'one'
        ref.getText(ref.getCurrentVersion().versionName) == 'two'
    }

    @Unroll
    def "a plain number from a REST client reads the same for #language"() {
        given:
        def eci = SecurityTestSupport.eci(ec)
        HttpServletRequest request = Stub(HttpServletRequest) { getRequestURI() >> '/rest/s1/x'; getContextPath() >> '' }
        eci.setWebFacade(Stub(WebFacade) { getRequest() >> request })

        when:
        ec.user.setLocale(new Locale(language))

        then:
        ec.l10n.parseNumber('23.99', null) == 23.99
        ec.l10n.parseNumber('-7', null) == -7

        cleanup:
        ec.user.setLocale(Locale.US)
        eci.setWebFacade(new WebFacadeStub(eci.ecfi, [:], [:], 'get'))

        where:
        language << ['de', 'nl', 'es', 'fr']
    }

    def "wasm and mjs files have their own MIME type"() {
        expect:
        ec.resource.getContentType('main.wasm') == 'application/wasm'
        ec.resource.getContentType('main.mjs') == 'application/javascript'
    }

    def "text reads back the same from a quoted string in a Vue attribute"() {
        expect:
        org.moqui.util.WebUtilities.encodeHtmlJsSafe(text) == encoded

        where:
        text             | encoded
        'Plain text'     | 'Plain text'
        'C:\\temp\\new'   | 'C:\\\\temp\\\\new'
        "O'Neil & Co"    | "O\\'Neil &amp; Co"
        'one\ntwo'       | 'one\\ntwo'
    }

    def "ordinary file and directory names are plain path elements"() {
        expect:
        WebUtilities.isPlainPathElement(name)
        where:
        name << ['dashboard', 'Find Example.xml', 'a.b.c', 'file..name.txt', '55500', 'straße', null]
    }

    def "a data load of records only stores a record"() {
        given:
        String propertyId = "FacadeFixTests" + System.currentTimeMillis()

        when:
        long loaded = 0
        SecurityTestSupport.withAuthzDisabled(ec) {
            loaded = ec.entity.makeDataLoader().recordsOnly(true).xmlText(
                    "<entity-facade-xml><moqui.basic.Enumeration enumId=\"${propertyId}\" description=\"Test\"/></entity-facade-xml>").load()
        }

        then:
        loaded == 1
        ec.entity.find("moqui.basic.Enumeration").condition("enumId", propertyId).useCache(false).disableAuthz().one()?.description == 'Test'
    }
}
