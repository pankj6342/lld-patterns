package com.ascent.recon.problems.zomato_clone.dto.transaction;

import lombok.Data;
import lombok.EqualsAndHashCode;

@EqualsAndHashCode(callSuper = true)
@Data
public class UPITransactionDetails extends TransactionDetails {
	String payeeUPIId;
	String receiverUPIId;
	String upiPIN;
}
