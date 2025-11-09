package com.ascent.recon.decorator.decorators.impl;

import com.ascent.recon.decorator.TextView;
import com.ascent.recon.decorator.decorators.AbstractTextDecorator;

public class ItalicTextDecorator extends AbstractTextDecorator {
	public ItalicTextDecorator(TextView textView) {
		super(textView);
	}
	@Override
	public void render(String text) {
		textView.render("<i>" + text + "</i>"); // Wrap text in italic tags
	}
}
