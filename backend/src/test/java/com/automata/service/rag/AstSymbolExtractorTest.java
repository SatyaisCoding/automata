package com.automata.service.rag;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.util.List;

import static org.junit.jupiter.api.Assertions.*;

@DisplayName("AstSymbolExtractor Unit Tests")
class AstSymbolExtractorTest {

    private AstSymbolExtractor extractor;

    @BeforeEach
    void setUp() {
        extractor = new AstSymbolExtractor();
    }

    @Test
    @DisplayName("Extracts Java package, classes, methods, and imports accurately")
    void testExtractJavaSymbols() {
        String javaSource = """
                package com.automata.service.payment;
                
                import java.util.List;
                import java.util.Optional;
                import com.automata.model.Payment;
                
                public class PaymentService {
                    private final String apiKey;
                    
                    public PaymentService(String apiKey) {
                        this.apiKey = apiKey;
                    }
                    
                    public Optional<Payment> processRefund(String paymentId, double amount) {
                        if (amount <= 0) {
                            throw new IllegalArgumentException("Invalid amount");
                        }
                        return Optional.empty();
                    }
                    
                    protected void validateTransaction(String txId) {
                        // validation logic
                    }
                }
                
                enum PaymentStatus {
                    SUCCESS, FAILED
                }
                """;

        CodeSymbol symbol = extractor.extractSymbols("com/automata/service/payment/PaymentService.java", javaSource);

        assertNotNull(symbol);
        assertEquals("com.automata.service.payment", symbol.getPackageName());
        assertTrue(symbol.getClasses().contains("PaymentService"));
        assertTrue(symbol.getClasses().contains("PaymentStatus"));

        assertTrue(symbol.getMethods().contains("processRefund"));
        assertTrue(symbol.getMethods().contains("validateTransaction"));
        assertFalse(symbol.getMethods().contains("if"), "Keywords must not be identified as methods");

        assertTrue(symbol.getImports().contains("java.util.List"));
        assertTrue(symbol.getImports().contains("com.automata.model.Payment"));
        assertFalse(symbol.isTestFile());
        assertTrue(symbol.getLineCount() > 20);
    }

    @Test
    @DisplayName("Extracts TypeScript classes, exported functions, and arrow functions")
    void testExtractTypeScriptSymbols() {
        String tsSource = """
                import { Request, Response } from 'express';
                import axios from 'axios';
                
                export interface RefundRequest {
                    amount: number;
                    reason: string;
                }
                
                export class CheckoutController {
                    async handleCheckout(req: Request, res: Response) {
                        return res.json({ status: 'ok' });
                    }
                }
                
                export const verifyWebhookSignature = (payload: string, sig: string) => {
                    return true;
                };
                
                export async function executeTransfer(account: string) {
                    // transfer
                }
                """;

        CodeSymbol symbol = extractor.extractSymbols("src/controllers/CheckoutController.ts", tsSource);

        assertNotNull(symbol);
        assertTrue(symbol.getClasses().contains("RefundRequest"));
        assertTrue(symbol.getClasses().contains("CheckoutController"));

        assertTrue(symbol.getMethods().contains("verifyWebhookSignature"));
        assertTrue(symbol.getMethods().contains("executeTransfer"));
        assertTrue(symbol.getImports().contains("express"));
        assertTrue(symbol.getImports().contains("axios"));
        assertFalse(symbol.isTestFile());
    }

    @Test
    @DisplayName("Extracts Python classes and function definitions")
    void testExtractPythonSymbols() {
        String pySource = """
                import os
                from datetime import datetime
                
                class BillingEngine:
                    def __init__(self, db_client):
                        self.db = db_client
                        
                    def process_monthly_invoices(self, tenant_id: str):
                        pass
                
                def calculate_taxes(amount: float):
                    return amount * 0.18
                """;

        CodeSymbol symbol = extractor.extractSymbols("app/services/billing.py", pySource);

        assertNotNull(symbol);
        assertTrue(symbol.getClasses().contains("BillingEngine"));
        assertTrue(symbol.getMethods().contains("process_monthly_invoices"));
        assertTrue(symbol.getMethods().contains("calculate_taxes"));
        assertTrue(symbol.getImports().contains("os"));
        assertTrue(symbol.getImports().contains("datetime"));
    }

    @Test
    @DisplayName("Accurately identifies test files across naming conventions")
    void testIsTestFile() {
        assertTrue(extractor.isTestFile("src/test/java/com/automata/PaymentServiceTest.java"));
        assertTrue(extractor.isTestFile("backend/tests/integration/OrderIT.java"));
        assertTrue(extractor.isTestFile("src/components/Button.spec.tsx"));
        assertTrue(extractor.isTestFile("services/auth.test.ts"));
        assertTrue(extractor.isTestFile("tests/test_billing.py"));

        assertFalse(extractor.isTestFile("src/main/java/com/automata/PaymentService.java"));
        assertFalse(extractor.isTestFile("src/controllers/Button.tsx"));
        assertFalse(extractor.isTestFile("services/billing.py"));
    }

    @Test
    @DisplayName("Extracts CamelCase classes, method calls, and exception types from Jira text")
    void testExtractQuerySymbols() {
        String issueDescription = """
                Production Incident: NullPointerException thrown during checkout!
                
                When a user calls CheckoutService.processPayment(), the PaymentGateway client
                fails with a PaymentProcessingException.
                
                Trace:
                at com.automata.service.CheckoutService.processPayment(CheckoutService.java:84)
                """;

        List<String> symbols = extractor.extractQuerySymbols(issueDescription);

        assertTrue(symbols.contains("NullPointerException"));
        assertTrue(symbols.contains("PaymentProcessingException"));
        assertTrue(symbols.contains("CheckoutService"));
        assertTrue(symbols.contains("PaymentGateway"));
        assertTrue(symbols.contains("processPayment"));
    }
}
