package com.ascent.recon.patterns.structural.decorator.decorators.impl;

import com.ascent.recon.patterns.structural.decorator.TextView;
import com.ascent.recon.patterns.structural.decorator.decorators.AbstractTextDecorator;

public class BoldTextDecorator extends AbstractTextDecorator {
	public BoldTextDecorator(TextView textView){
		super(textView);
	}

	@Override
	public void render(String text) {
		textView.render("<b>" + text + "</b>"); // Wrap text in bold tags
	}
}
