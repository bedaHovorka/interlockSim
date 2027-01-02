package cz.vutbr.fit.interlockSim.xml

import org.xml.sax.SAXException
import java.io.IOException
import java.io.StringReader
import javax.xml.XMLConstants
import javax.xml.transform.stream.StreamSource
import javax.xml.validation.SchemaFactory

actual class XmlSchemaValidator actual constructor() {
	private val schema =
		run {
			val schemaFactory = SchemaFactory.newInstance(XMLConstants.W3C_XML_SCHEMA_NS_URI)
			// A layout file needs no outside resource. Do not fetch an external DTD or schema,
			// and turn on secure processing, which also caps entity expansion.
			schemaFactory.setFeature(XMLConstants.FEATURE_SECURE_PROCESSING, true)
			schemaFactory.setProperty(XMLConstants.ACCESS_EXTERNAL_DTD, "")
			schemaFactory.setProperty(XMLConstants.ACCESS_EXTERNAL_SCHEMA, "")
			schemaFactory.newSchema(StreamSource(StringReader(XmlSchemaContent.SCHEMA_XSD)))
		}

	actual fun validate(xmlContent: String): XmlValidationResult =
		try {
			val validator = schema.newValidator()
			// The validator parses the instance document, so it gets the same limits.
			validator.setFeature(XMLConstants.FEATURE_SECURE_PROCESSING, true)
			validator.setProperty(XMLConstants.ACCESS_EXTERNAL_DTD, "")
			validator.setProperty(XMLConstants.ACCESS_EXTERNAL_SCHEMA, "")
			validator.validate(StreamSource(StringReader(xmlContent)))
			XmlValidationResult.success()
		} catch (e: SAXException) {
			XmlValidationResult.failure(listOf(e.message ?: "Validation failed"))
		} catch (e: IOException) {
			XmlValidationResult.failure(listOf(e.message ?: "I/O error during validation"))
		}
}
