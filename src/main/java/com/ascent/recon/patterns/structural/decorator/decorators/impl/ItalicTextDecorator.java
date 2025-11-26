package com.ascent.recon.patterns.structural.decorator.decorators.impl;

import com.ascent.recon.patterns.structural.decorator.TextView;
import com.ascent.recon.patterns.structural.decorator.decorators.AbstractTextDecorator;

public class ItalicTextDecorator extends AbstractTextDecorator {
	public ItalicTextDecorator(TextView textView) {
		super(textView);
	}
	@Override
	public void render(String text) {
		textView.render("<i>" + text + "</i>"); // Wrap text in italic tags
	}
}
