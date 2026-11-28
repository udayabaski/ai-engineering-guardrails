package example.guardrails.service;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import org.junit.jupiter.api.Test;
import org.xml.sax.SAXException;

/** External entities are refused; plain invoices still parse. */
class InvoiceParserTest {
  @Test
  void refusesExternalEntities() {
    String xml = "<?xml version=\"1.0\"?><!DOCTYPE invoice [<!ENTITY x SYSTEM \"file:///etc/hosts\">]>"
        + "<invoice number=\"INV-7\"><note>&x;</note></invoice>";
    assertThatThrownBy(() -> InvoiceParser.number(xml)).isInstanceOf(SAXException.class);
  }

  @Test
  void parsesAPlainInvoice() throws Exception {
    assertThat(InvoiceParser.number("<invoice number=\"INV-7\"/>")).isEqualTo("INV-7");
  }
}
