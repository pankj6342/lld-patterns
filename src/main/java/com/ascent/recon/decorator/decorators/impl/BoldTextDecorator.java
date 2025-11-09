package com.ascent.recon.decorator.decorators.impl;

import com.ascent.recon.decorator.TextView;
import com.ascent.recon.decorator.decorators.AbstractTextDecorator;

public class BoldTextDecorator extends AbstractTextDecorator {
	public BoldTextDecorator(TextView textView){
		super(textView);
	}

	@Override
	public void render(String text) {
		textView.render("<b>" + text + "</b>"); // Wrap text in bold tags
	}
}
