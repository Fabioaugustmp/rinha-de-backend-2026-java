package com.rinha.fraud;

import com.rinha.fraud.api.dto.CustomerDto;
import com.rinha.fraud.api.dto.ErrorResponse;
import com.rinha.fraud.api.dto.FraudRequest;
import com.rinha.fraud.api.dto.FraudResponse;
import com.rinha.fraud.api.dto.LastTransactionDto;
import com.rinha.fraud.api.dto.MerchantDto;
import com.rinha.fraud.api.dto.TerminalDto;
import com.rinha.fraud.api.dto.TransactionDto;
import org.springframework.aot.hint.annotation.RegisterReflectionForBinding;
import org.springframework.boot.SpringApplication;
import org.springframework.boot.autoconfigure.SpringBootApplication;

@SpringBootApplication
@RegisterReflectionForBinding({
    FraudRequest.class,
    FraudResponse.class,
    TransactionDto.class,
    CustomerDto.class,
    MerchantDto.class,
    TerminalDto.class,
    LastTransactionDto.class,
    ErrorResponse.class
})
public class FraudApplication {

    public static void main(String[] args) {
        // Required for Panama Vector API in Native Image
        System.setProperty("jdk.incubator.vector.VECTOR_ACCESS_OOB_CHECK", "0");
        SpringApplication.run(FraudApplication.class, args);
    }
}
