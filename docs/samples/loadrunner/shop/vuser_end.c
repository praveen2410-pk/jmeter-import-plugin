vuser_end()
{
	web_url("logout", "URL=https://www.shop.io/logout", "Mode=HTML", LAST);
	return 0;
}
