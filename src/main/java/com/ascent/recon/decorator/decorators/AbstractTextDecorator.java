package com.ascent.recon.decorator.decorators;

import com.ascent.recon.decorator.TextView;

public abstract class AbstractTextDecorator implements TextView {
	protected final TextView textView;
	public AbstractTextDecorator(TextView textView) {
		this.textView = textView;
	}
	public abstract void render(String text);
}
